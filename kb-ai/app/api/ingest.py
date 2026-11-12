"""§4.1 POST /ai/ingest —— 异步受理。

受理与处理分开：这里只做**契约校验 + 落一个后台任务 + 立刻回 `accepted`**。
真正的解析/切片/落库/回调在 app/ingest/service.py。理由见那边的模块注释
（一句话：大文档的处理时间会超过 Java 侧 60s 的读超时）。
"""

from __future__ import annotations

import logging

from fastapi import APIRouter, BackgroundTasks, Depends

from .. import tracing
from ..config import Settings, get_settings
from ..errors import bad_request
from ..ingest import jobs, worker
from ..schemas import IngestReq, IngestResp

logger = logging.getLogger(__name__)

router = APIRouter()

#: 支持的文件类型。与 §4.1 的字段说明一致（`pdf` / `docx` / `md` / `txt`）。
#: 在这里先挡一道，是为了**在受理阶段就拒绝**，而不是等后台任务跑起来再报错 ——
#: 后者会让调用方先拿到 `accepted: true`，然后过一个回调才被告知"格式不支持"。
SUPPORTED_FILE_TYPES = ("pdf", "docx", "md", "markdown", "txt", "text")


@router.post("/ingest", response_model=IngestResp)
def ingest(
    req: IngestReq,
    background: BackgroundTasks,
    settings: Settings = Depends(get_settings),
) -> IngestResp:
    file_type = (req.fileType or "").strip().lower()
    if file_type not in SUPPORTED_FILE_TYPES:
        raise bad_request(
            f"不支持的 fileType={req.fileType!r}，支持：{' / '.join(SUPPORTED_FILE_TYPES)}"
        )
    if not (req.deptId or "").strip():
        # §4.1 用加粗标了它是「权限过滤字段」。这里拒绝是**刻意把安静的失败变响**：
        # 少一个 deptId，切片元数据里就没有权限字段，检索层的部门过滤形同虚设，
        # 而且这一步不会产生任何一条错误日志。详见 schemas.IngestReq.deptId 的注释。
        raise bad_request("deptId 不能为空 —— 它是切片元数据里的权限过滤字段，缺了检索层就没法过滤部门")

    trace_id = tracing.require()
    payload = req.model_dump()
    payload["chunkSize"] = req.chunkSize if req.chunkSize is not None else settings.default_chunk_size
    payload["chunkOverlap"] = req.chunkOverlap if req.chunkOverlap is not None else settings.default_chunk_overlap
    if payload["chunkSize"] <= 0 or not 0 <= payload["chunkOverlap"] < payload["chunkSize"]:
        raise bad_request("切片长度必须为正，重叠长度必须在 0 到切片长度之间")
    try:
        task_id = jobs.enqueue(settings.db_path, payload, trace_id)
    except jobs.ConflictingJob as exc:
        from ..errors import ApiError
        raise ApiError(409, "ingest_conflict", str(exc)) from exc
    background.add_task(worker.run_job, settings, task_id)

    logger.info(
        "ingest 受理 taskId=%s docId=%s kbId=%s type=%s indexVersion=%s traceId=%s",
        task_id, req.docId, req.kbId, file_type, req.indexVersion, trace_id,
    )
    return IngestResp(accepted=True, taskId=task_id)
