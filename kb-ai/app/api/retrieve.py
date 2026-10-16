"""§4.2 POST /ai/retrieve —— 只检索不生成。

【本文件只做 HTTP 层的事】
契约解析 → 调 `app/retrieval.search()` → 组装响应。真正的检索规则
（权限过滤落在候选集、空范围 fail-closed、没有的能力报 503、RRF 融合）
都在 `app/retrieval.py`，**与 `/ai/chat` 共用同一份** —— 两个入口各写一遍
迟早会漂移成"直连 kb-ai 一个结果、经 Java 打问答另一个结果"。

这里保留的只有"接口自己才关心"的东西：请求/响应的字段形态、以及那条
带 `候选/命中` 的 INFO 日志。
"""

from __future__ import annotations

import logging

from fastapi import APIRouter, Depends

from .. import tracing
from ..config import Settings, get_settings
from ..retrieval import dedupe, search
from ..schemas import RetrieveReq, RetrieveResp

logger = logging.getLogger(__name__)

router = APIRouter()


@router.post("/retrieve", response_model=RetrieveResp)
def retrieve(req: RetrieveReq, settings: Settings = Depends(get_settings)) -> RetrieveResp:
    result = search(
        settings,
        question=req.question,
        # Java 侧调试接口默认 10（§3.6.6），比问答的 5 宽 —— 这是**接口自己的**默认值，
        # 所以留在这一层，不塞进 search()。
        top_k=req.topK or 10,
        dept_ids=dedupe(req.deptIds),
        kb_ids=dedupe(req.kbIds),
        mode=req.retrievalMode,
        enable_rerank=bool(req.enableRerank),
    )

    logger.info(
        "retrieve 完成 traceId=%s mode=%s topK=%d 候选=%d 命中=%d costMs=%d",
        tracing.current(), result.mode, req.topK or 10,
        result.candidates, len(result.segments), result.cost_ms,
    )
    return RetrieveResp(segments=result.segments, costMs=result.cost_ms)
