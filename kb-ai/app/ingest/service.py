"""ingest 的编排：解析 → 切片 → 落库 → 回调 Java。

【受理与处理是分开的】
接口立刻返回 `{accepted: true, taskId}`（§4.1 的"异步受理"），真正的活在后台跑。
理由是解析 + 切片可能是几十秒级的操作，而 Java 侧的出站读超时是 60s
（`kb.ai.read-timeout`）—— 把它做成同步的，大文档必然撞超时，而超时的语义是
"Java 收到 40001（超时）"，Python 那边其实还在跑、还会回调，状态就乱了。

任务由 jobs.py 在 SQLite 持久化，worker.py 负责租约、重启恢复和结果重发。
处理函数复用解析与索引流程，提交前检查处理权，最终结果先保存再回调 Java。

【回调为什么要重试，而 Java→Python 那条路却不重试】
判据只有一条：**重发安不安全**。
  - `/ai/ingest` 按文档与索引版本复用持久任务，重复投递返回原 taskId；
  - 而 kb-ai → Java 的 `#36` 回调**可以**重试：Java 侧 `DocIngestServiceImpl` 有
    幂等判据（同一 `docId` + `indexVersion` 重复回调会被认成 DUPLICATE，
    不改状态、返回 `applied: false`）。重发不会让状态跳错。
  - 而**丢掉一条回调**的后果很重：文档永远停在 PARSING，界面上一直转圈，
    没有日志、没有错误码，用户只能反复重传。
  两个方向一个安全一个不安全，所以一个重试一个不重试 —— 这不是不对称，是同一个判据。
"""

from __future__ import annotations

import logging
import time
from collections.abc import Callable

import httpx

from .. import tracing
from ..config import INTERNAL_TOKEN_HEADER, TRACE_ID_HEADER, Settings
from ..errors import ApiError
from ..store import bm25, db
from . import chunk as chunker
from .parse import parse as parse_document
from .jobs import LeaseLost

logger = logging.getLogger(__name__)

#: 回调 Java 的重试次数（含第一次）。3 次、间隔 0.5s/1s ——
#: Java 侧就在本机/内网，失败通常是"那一刻正在重启"，短间隔足够。
CALLBACK_ATTEMPTS = 3
_CALLBACK_BACKOFF_SECONDS = (0.5, 1.0)


def process(req: dict, settings: Settings, trace_id: str | None, *,
            result_sink: Callable[[dict, bool], None] | None = None, write_guard=None) -> None:
    """跑完整条 ingest 的外壳：绑定 traceId 后交给 `_process_inner`。

    **为什么要在这里自己 bind traceId**：本函数跑在 `BackgroundTasks` 里，
    那时请求中间件已经复位了 traceId（它在 `call_next` 返回后就 unbind，
    而 background task 还要更晚一点才执行）。不重新 bind 的话，
    ingest 这一段的日志时间线会全是 `[-]` —— 而"文档处理失败"恰恰是最需要
    拿 traceId 串起来看的一段。
    """
    token = tracing.bind(trace_id) if trace_id else None
    try:
        _process_inner(req, settings, trace_id, result_sink=result_sink, write_guard=write_guard)
    finally:
        if token is not None:
            tracing.unbind(token)


def _process_inner(req: dict, settings: Settings, trace_id: str | None, *, result_sink=None, write_guard=None) -> None:
    """解析与提交索引，持久任务保存结果后再由 worker 回调。"""
    started = time.perf_counter()
    doc_id = req["docId"]
    index_version = int(req["indexVersion"])
    chunk_size = int(req["chunkSize"] if req.get("chunkSize") is not None else settings.default_chunk_size)
    chunk_overlap = int(req["chunkOverlap"] if req.get("chunkOverlap") is not None else settings.default_chunk_overlap)

    status = "READY"
    error_message: str | None = None
    chunk_count: int | None = None
    retryable = False

    try:
        # 1) 解析
        document = parse_document(req["fileUrl"], req.get("fileType", ""), settings.max_document_chars)
        logger.info(
            "ingest 解析完成 docId=%s type=%s blocks=%d chars=%d pages=%d",
            doc_id, req.get("fileType"), len(document.blocks), document.char_count, document.page_count,
        )

        # 2) 切片
        chunks = chunker.split(document.blocks, chunk_size, chunk_overlap)
        if not chunks:
            raise ApiError(422, "document_unreadable", "切片结果为空（解析出的正文切不出任何片段）")

        # 3) 组装
        rows = [
            {
                "segment_id": db.segment_id_for(doc_id, index_version, piece.index),
                "kb_id": req["kbId"],
                "doc_title": req.get("docTitle"),
                "heading_path": piece.heading_path,
                "page_no": piece.page_no,
                "dept_id": req["deptId"],
                "acl_dept_ids": req.get("aclDeptIds") or [],
                # 本机没有 OCR 依赖，如实写 0 —— 不假装扫描件也处理过了
                "ocr": document.ocr,
                "chunk_index": piece.index,
                "content": piece.text,
            }
            for piece in chunks
        ]

        # 4) 向量化 —— 必须在落库**之前**完成
        #    顺序是硬规则：embedding 失败就整篇 FAILED（一行都不写），
        #    不能出现"切片进库了、向量却没有"的半成品 —— 那种状态会让同一批数据里
        #    bm25 可检索、向量通道永远召回不到它，而且不报任何错。
        from ..embedding import build_provider  # 局部 import：避免 config → embedding → errors 的环

        provider = build_provider(settings)
        if provider.configured:
            from ..store import vector as vector_store

            embedded = provider.embed_documents([piece.text for piece in chunks])
            if len(embedded) != len(rows):
                # 防御：provider 的契约是"与入参一一对应"，返回少了说明上游坏了。
                raise ApiError(
                    502, "embedding_bad_response",
                    f"embedding 返回 {len(embedded)} 条，期望 {len(rows)} 条",
                )
            for row, vec in zip(rows, embedded):
                row["vector"] = vector_store.pack(vec)
            logger.info(
                "ingest 向量化 docId=%s provider=%s dim=%s chunks=%d",
                doc_id, provider.name, provider.dimension, len(embedded),
            )

        chunk_count = db.replace_document(settings.db_path, doc_id, index_version, rows, write_guard=write_guard)
        # 提交成功才失效；拒绝的旧任务不能驱逐新版本缓存。
        bm25.invalidate(row["segment_id"] for row in rows)
        logger.info("ingest 落库完成 docId=%s indexVersion=%s chunks=%d", doc_id, index_version, chunk_count)

    except LeaseLost:
        raise
    except db.StaleIndexVersion as exc:
        status = "FAILED"
        error_message = "索引版本已过期，本次任务未写入"
        logger.info("ingest 跳过旧版本 docId=%s indexVersion=%s：%s", doc_id, index_version, exc)
    except ApiError as exc:
        status = "FAILED"
        error_message = exc.message
        retryable = exc.status_code >= 500
        logger.warning("ingest 失败 docId=%s：%s", doc_id, exc.message)
    except Exception as exc:  # 兜底：任何未预期的异常也要变成 FAILED 回调，不留悬空状态
        status = "FAILED"
        error_message = f"内部错误：{type(exc).__name__}"
        retryable = True
        logger.exception("ingest 未预期失败 docId=%s", doc_id)

    cost_ms = int((time.perf_counter() - started) * 1000)

    # 5) 回调 Java（§3.7.1）
    payload = {
        "docId": doc_id,
        "status": status,
        "indexVersion": index_version,
        "errorMessage": error_message,
        "costMs": cost_ms,
    }
    # chunkCount：**不传**与"传 0"语义不同（Java 的 IngestCallbackReq 里是包装类型，
    # "不传"= 这次没报数，不该把库里的值抹成 0）。失败时不传。
    if chunk_count is not None:
        payload["chunkCount"] = chunk_count

    if result_sink is not None:
        result_sink(payload, retryable)
        return

    ok = notify_java(settings, req["callbackUrl"], payload, trace_id)
    if not ok:
        # 这一条是本服务最需要被看见的失败：状态没推回去 = 文档永远 PARSING，
        # 而 Java 侧不会有任何报错（它只是在等一条永远不来的回调）。
        logger.error(
            "回调 Java 失败，文档状态可能停在 PARSING docId=%s status=%s callbackUrl=%s traceId=%s",
            doc_id, status, req["callbackUrl"], trace_id,
        )


def notify_java(settings: Settings, callback_url: str, payload: dict, trace_id: str | None, *,
                allow_missing_document: bool = False) -> bool:
    """把状态推给 Java 的 `/internal/**`。返回**这次回调是否需要人工关注**。

    Java 的响应是统一返回体 `{code,message,data,traceId}`，`data` 是
    `{accepted, applied, reason}` 三个字段，三个的分工不同（见 `IngestCallbackVO` 的注释）：
      - `accepted=true` → 受理了（**受理即不需要重发**），返回值 True；
      - `accepted=false` → 不受理，目前只有 `DOC_NOT_FOUND`（文档已删或 docId 不对）。
        重试不会自愈，但它意味着"状态没推回去"，所以要按失败**报出来**；
      - `applied` → 库里是否真的改了。**false 不代表失败**（幂等吞掉、版本不符都算正常业务结论），
        只写进日志。
    """
    url = settings.callback_url(callback_url)
    headers = {INTERNAL_TOKEN_HEADER: settings.internal_token}
    if trace_id:
        headers[TRACE_ID_HEADER] = trace_id

    last_error = ""
    for attempt in range(1, CALLBACK_ATTEMPTS + 1):
        try:
            response = httpx.post(
                url, json=payload, headers=headers,
                timeout=httpx.Timeout(settings.callback_timeout_seconds, connect=3.0),
            )
        except httpx.HTTPError as exc:
            last_error = f"{type(exc).__name__}: {exc}"
            logger.warning("回调 Java 第 %d/%d 次失败（%s）url=%s", attempt, CALLBACK_ATTEMPTS, last_error, url)
        else:
            if response.status_code == 401:
                # 401 = X-Internal-Token 不匹配。重试没有意义（配置错了不会自己好），
                # 单独拎出来是因为这个原因最容易被人忽略 —— 表现是"回调永远失败"，
                # 而日志里的 401 很容易被当成"Java 没起"。
                logger.error(
                    "回调 Java 被拒（401）：KB_AI_INTERNAL_TOKEN 与 Java 的 kb.internal.token 不一致，"
                    "重试无用。url=%s", url,
                )
                return False
            if response.status_code >= 500:
                last_error = f"HTTP {response.status_code}"
                logger.warning("回调 Java 第 %d/%d 次遇到服务端错误（%s）", attempt, CALLBACK_ATTEMPTS, last_error)
            elif response.status_code >= 400:
                # 4xx 是"请求本身有问题"（契约不符），重试还是同一个结果
                logger.error(
                    "回调 Java 被拒（HTTP %d）：%s —— 这多半是契约不符（字段名/类型），重试无用",
                    response.status_code, response.text[:300],
                )
                return False
            else:
                # 统一返回体：code=0 才算受理。accepted=false 是正常业务结论（如幂等被吞），
                # 通信本身是成功的，不做重试。
                try:
                    body = response.json()
                except ValueError:
                    logger.warning("回调 Java 未返回有效 JSON，保留待发送结果")
                    return False
                if not isinstance(body, dict):
                    return False
                if body.get("code") == 0:
                    data = body.get("data") or {}
                    if not isinstance(data, dict):
                        return False
                    accepted = data.get("accepted")
                    if accepted is False:
                        if allow_missing_document and data.get("reason") == "DOC_NOT_FOUND":
                            logger.info("文档已删除，结束回调任务 docId=%s", payload.get("docId"))
                            return True
                        # Java 侧**不受理**。目前只有 DOC_NOT_FOUND（文档已删，或 docId 不对）。
                        # 重试确实没用，但它也不该被当成一次成功悄悄放过 ——
                        # 按 `IngestCallbackVO` 的口径，accepted=false 的处置是"告警排查"：
                        # 状态没推回去、界面会一直转圈，而这条日志是唯一的线索。
                        # 漏看 accepted 的后果实测是：一条 ERROR 级的故障被记成 INFO 级成功。
                        logger.error(
                            "回调 Java 未被受理 docId=%s status=%s reason=%s"
                            "（不受理=调用方数据有问题，重试不会自愈）",
                            payload.get("docId"), payload.get("status"), data.get("reason"),
                        )
                        return False
                    if accepted is not True:
                        return False
                    if data.get("applied") is False and data.get("reason") == "CONCURRENT_UPDATE":
                        logger.info("回调遇到并发状态更新，保留结果稍后重发 docId=%s", payload.get("docId"))
                        return False
                    logger.info(
                        "回调 Java 成功 docId=%s status=%s applied=%s reason=%s",
                        payload.get("docId"), payload.get("status"), data.get("applied"), data.get("reason"),
                    )
                    return True
                logger.error("回调 Java 被业务拒绝：code=%s message=%s", body.get("code"), body.get("message"))
                return False

        if attempt < CALLBACK_ATTEMPTS:
            time.sleep(_CALLBACK_BACKOFF_SECONDS[min(attempt - 1, len(_CALLBACK_BACKOFF_SECONDS) - 1)])

    logger.error("回调 Java 彻底失败（%d 次）：%s", CALLBACK_ATTEMPTS, last_error)
    return False
