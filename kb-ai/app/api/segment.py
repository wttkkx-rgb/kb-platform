"""§3.5.11 的后端：`GET /ai/segment/{segmentId}` —— 按切片 ID 取一条原文。

【这个接口补的是什么洞】
Java 的 `GET /api/doc/{id}/segments/{segmentId}` 要给引用溯源的右侧栏展示"这段原文
出自哪里"。正文与标题路径/页码都在本服务的 `chunk` 表里，Java 侧一个字都没存
（`kb_doc_segment` 已在 V7 删掉），所以那边只能转调这里。

【为什么是 GET + 路径参数，而不是像其它接口那样 POST + 请求体】
这条接口**只读、无副作用、参数就一个**，而且那个参数值的形态是确定的
`{docId}-{indexVersion}-{chunkIndex}`（见 `store.db.segment_id_for`）——
只含数字和短横线，不需要 URL 编码，放进路径不会有歧义。
反过来用 POST 就得为"取一条只读数据"编一个请求体，调用方多一层构造。

【为什么不要求 X-Internal-Token】
只有 `/ai/purge` 要求（见 `api/purge.py` 的说明）：那个接口**会改数据**，
一旦被别的进程调到就是丢数据。这个接口读一条切片、不写任何东西，
加 token 只是多一处"配错就整条链路 401"的失败点。真正的闸门在 Java：
`/internal/**` 有内部密钥 + nginx 打 404，`/api/doc/{id}/segments/{segmentId}`
有登录态与库级 READ 校验 —— 而且 `kb-ai` 本来就不对外暴露（只给 Java 调）。

【404 而不是空正文】
切片不存在就返回 404 + `segment_not_found`。返回 200 + 空 content 会让 Java 那边
无法区分"这段切片就是空的"（不可能，空切片在 ingest 阶段就被拒了）和
"这个 ID 根本不存在"（重跑过索引、或文档被删了）—— 而后者要给用户看的文案完全不同。
"""

from __future__ import annotations

import logging

from fastapi import APIRouter, Depends

from .. import errors, tracing
from ..config import Settings, get_settings
from ..schemas import Segment
from ..store import db

logger = logging.getLogger(__name__)

router = APIRouter()


@router.get("/segment/{segment_id}", response_model=Segment)
def segment(segment_id: str, settings: Settings = Depends(get_settings)) -> Segment:
    row = db.get_chunk(settings.db_path, segment_id)
    if row is None:
        # 记 INFO 而不是 WARNING：重建索引之后旧 segmentId 失效是**正常现象**
        # （新版本号进了 ID，旧的查不到），而前端的引用卡片本来就允许"点开时已经过期"。
        logger.info("segment 不存在 segmentId=%s traceId=%s", segment_id, tracing.current())
        raise errors.not_found(
            f"切片不存在：{segment_id}（可能已被重建索引或删除）",
            error="segment_not_found",
        )

    logger.info(
        "segment 命中 segmentId=%s docId=%s chars=%d traceId=%s",
        segment_id, row["doc_id"], int(row["char_count"] or 0), tracing.current(),
    )
    return Segment(
        segmentId=row["segment_id"],
        docId=row["doc_id"],
        docTitle=row["doc_title"],
        headingPath=row["heading_path"],
        pageNo=row["page_no"],
        content=row["content"],
        # 分数不是这条切片自己的属性 —— 它是"某一次检索给这一段的打分"。
        # 单个取原文时没有检索上下文，所以这三个字段如实留空，
        # 而不是去猜一个 0.0（0 分和"没算过"是两件事）。
    )
