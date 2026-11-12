"""§4.6 POST /ai/purge —— Java 删文档 / 删库时，把 kb-ai 侧的切片一起清掉。

【这个接口补的是什么洞】
Java 的 `DELETE /api/doc/{id}` 会删 `kb_doc` 行、并（在 `AfterCommit` 里）
删对象存储里的原始文件 —— 但它删不掉 kb-ai 里的切片，因为那在另一个进程、
另一个库里。而检索的候选集是：

    WHERE kb_id IN (可见库) AND dept_id IN (可见部门)

**文档被删了，库还在**，那批切片就原样留在候选集里，于是"已经删掉的文档"
照样能被问答召回、还能被引用。用户以为自己删干净了，其实没有。

【删库为什么也调它（虽然"看起来"不会漏）】
`kb_doc` 逻辑删除后，被删的库不在 Java 的 `accessibleKbIds` 里，
切片天然被 `kb_id IN (...)` 过滤掉 —— 所以**检索上**确实不漏。
但那是"靠另一处条件碰巧挡住"，库里的行还在，占着磁盘、也占着未来某个
"按库统计/清理"的口径。既然要补这条链路，两种删除都调，代价只是一次 HTTP。

【为什么用 POST，不用 DELETE】
批量删要带 body（`docIds` 数组），而 `DELETE` 带 body 的语义各家实现不一致 ——
JDK 的 `HttpClient` 直接拒绝（`java.net.http` 不发 DELETE 的 body）。
POST 语义上不完美，但两侧行为可预期，胜过一个"文档上支持、实现里不一定"的形态。

【为什么是 POST 不是 `DELETE /ai/kb/{id}`】
清整库与删几个文档是**同一个动作的两个粒度**，不是两种资源。单接口双模式 →
Java 侧只有一个 `AiClient#purge` 方法、一套 DTO、一处错误收敛。

【鉴权】
所有 /ai 业务接口由 main.py 在统一路由组校验 X-Internal-Token。
密钥复用 KB_AI_INTERNAL_TOKEN（= Java 的 kb.internal.token）。

【失败一律返回非 2xx，让 Java 侧的日志里有东西】
Java 的调用点在 `AfterCommit` 里、失败只记 `log.error`（重试是唯一补救手段）。
所以这里**不做"尽力而为"的降级**：查库出错就照常抛 500，让 Java 记一条能搜到的错误。
吞掉异常只会得到"文档删了，切片还在，日志里一个字都没有"。
"""

from __future__ import annotations

import logging

from fastapi import APIRouter, Depends

from .. import tracing
from ..config import Settings, get_settings
from ..schemas import PurgeReq, PurgeResp
from ..ingest import jobs
from ..store import bm25, db

logger = logging.getLogger(__name__)

router = APIRouter()


@router.post("/purge", response_model=PurgeResp)
def purge(req: PurgeReq, settings: Settings = Depends(get_settings)) -> PurgeResp:
    jobs.cancel(settings.db_path, req.kbId, req.docIds)
    result = db.purge_kb(settings.db_path, req.kbId, req.docIds)

    # 清完顺手丢掉这些切片的分词缓存（与 ingest 覆盖写库时同一套做法）。
    # 顺序无所谓：缓存只是加速，查库才是真相 —— 但**不丢**的话，
    # 同一 doc+version 重新 ingest 后内容变了，缓存里还是旧分词（见 bm25 的 docstring）。
    bm25.invalidate(result.segment_ids)

    # 这一行是排查的主要入口：Java 侧只在失败时记 error，成功时是它自己记日志；
    # 两边对不上（Java 说删了 3 篇、这里 matchedDocs=2）时，靠 docIds 的数量差定位
    # "哪一篇从没成功 ingest 过"。
    logger.info(
        "purge 完成 traceId=%s kbId=%s 请求docIds=%s 命中文档=%d 删除切片=%d",
        tracing.current(), req.kbId,
        "整库" if req.docIds is None else len(req.docIds),
        result.matched_docs, result.deleted_chunks,
    )
    return PurgeResp(deletedChunks=result.deleted_chunks, matchedDocs=result.matched_docs)
