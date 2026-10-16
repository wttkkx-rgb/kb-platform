"""§4.2 POST /ai/retrieve —— 只检索不生成。

【本文件要守住的三条】
  1. **权限过滤在候选集构建时就完成**，不是拿到结果再筛（§4.2 的硬性要求）。
     落在代码上就是：`db.visible_rows(...)` 先按 `kbIds` + `deptIds` 取出可见集合，
     BM25 索引**只建在这个集合上**。详见 app/store/bm25.py 的模块注释
     （那里解释了为什么"全库索引 + 事后筛"连打分都是错的）。
  2. **空范围 fail-closed**：`kbIds` 为空就返回空结果，绝不"当成不过滤"往下走。
     这个判断与 Java 侧 `ChatProxyServiceImpl` 的短路是同一口径的两道防线。
  3. **没有的能力就报错，不降级**。embedding 没接 → `vector` / `hybrid` 返回 503，
     而不是悄悄用 BM25 顶替 —— 后者会让"我要的是混合检索，为什么结果这么差"
     变成一个查不出来的问题。
"""

from __future__ import annotations

import logging
import time
from typing import Any, Iterable, Sequence

from fastapi import APIRouter, Depends

from .. import tracing
from ..config import Settings, get_settings
from ..embedding import build_provider
from ..errors import bad_request, not_configured
from ..schemas import RetrieveReq, RetrieveResp, Segment
from ..store import bm25, db

logger = logging.getLogger(__name__)

router = APIRouter()

#: 支持的模式。
#: `bm25` 是纯关键词通道，**不需要 embedding** —— 因此在向量检索接上之前，
#: 它是本服务唯一能真正跑通的模式，也是当前唯一可被验收的检索路径。
#: `vector` / `hybrid` 需要 embedding provider（未配置时 503）。
#: `auto`（§3.6.5 问答接口的值）**刻意不收**，与 Java 侧 `ChatProxyServiceImpl` 同一个理由：
#: "让服务端挑"与"把挑的过程摊开"是矛盾的，而 /ai/retrieve 的用途是后者。
SUPPORTED_MODES = ("bm25", "vector", "hybrid")

#: 不传模式时的默认值。**与 Java 侧保持一致（hybrid）**，不制造第二套默认值 ——
#: 两套默认值的坏处是"直连 kb-ai 测出来是一个结果，经 Java 打过来是另一个结果"。
#: 代价：embedding 未接时，不传模式会得到 503（这是刻意的，不是缺陷）。
DEFAULT_MODE = "hybrid"

#: RRF（Reciprocal Rank Fusion）的平滑常数。60 是原论文给的经典值：
#: 它决定了"第 1 名比第 2 名多值多少分"，值越小越看重头部。
RRF_K = 60


def _wide(top_k: int) -> int:
    """融合前每条通道各取多少候选。

    取 `top_k` 的 3 倍、至少 20：只取 `top_k` 的话，一个"在 BM25 里排第 15"的
    好片段会因为另一条通道没召回它就彻底出局 —— 而融合的意义正是把
    "两条通道各看上一眼"的东西捞回来。
    """
    return max(top_k * 3, 20)


@router.post("/retrieve", response_model=RetrieveResp)
def retrieve(req: RetrieveReq, settings: Settings = Depends(get_settings)) -> RetrieveResp:
    started = time.perf_counter()

    question = (req.question or "").strip()
    if not question:
        raise bad_request("question 不能为空")

    mode = _normalize_mode(req.retrievalMode)
    top_k = req.topK or 10
    dept_ids = _dedupe(req.deptIds)
    kb_ids = _dedupe(req.kbIds)

    if not dept_ids:
        # pydantic 的 min_length=1 已经挡了空列表，这里是防"全是空白字符串"那种形态。
        raise bad_request("deptIds 不能为空 —— 权限过滤依赖它，空集合无法保证只召回该看的切片")

    provider = build_provider(settings)
    if mode in ("vector", "hybrid") and not provider.configured:
        # 503（不是 400）：请求本身没问题，是本服务当下没有这个能力。
        # 消息里说明"不是故障"以及"怎么才能用上"，避免排查的人去翻 Java 代码。
        raise not_configured(
            f"retrievalMode={mode} 需要 embedding，但当前 KB_AI_EMBEDDING_PROVIDER=none。"
            "本轮只有 bm25 模式可用（它是纯关键词通道，不需要 embedding）。"
            "详见 kb-ai/README.md 的「接入 embedding」一节。",
            error="embedding_not_configured",
        )

    if not kb_ids:
        # fail-closed。Java 侧已经在空集合时短路、根本不会调到这里；
        # 这一层再挡一次是因为"Java 是唯一防线"本身就是风险 ——
        # 若哪天有人直连 kb-ai（或 Java 的短路被改坏），空 kbIds 会被解读成"不限库"，
        # 那就是全库检索。
        logger.warning(
            "kbIds 为空，按 fail-closed 返回空结果（不查库）traceId=%s", tracing.current()
        )
        return RetrieveResp(segments=[], costMs=_elapsed_ms(started))

    # ---- 候选集：权限过滤在这里生效 ----
    rows = db.visible_rows(settings.db_path, dept_ids, kb_ids)
    by_id: dict[str, Any] = {row["segment_id"]: row for row in rows}
    logger.debug(
        "retrieve 候选集 traceId=%s mode=%s deptIds=%s kbIds=%s candidates=%d",
        tracing.current(), mode, dept_ids, kb_ids, len(rows),
    )

    bm25_scores: dict[str, float] = {}
    vector_scores: dict[str, float] = {}
    bm25_rank: list[str] = []
    vector_rank: list[str] = []

    if mode in ("bm25", "hybrid") and rows:
        index = bm25.load_index(rows, settings)
        if index is not None:
            pairs = index.top(question, _wide(top_k))
            bm25_rank = [segment_id for segment_id, _ in pairs]
            bm25_scores = {segment_id: score for segment_id, score in pairs}

    if mode in ("vector", "hybrid"):
        # 本轮不可达：provider 只有 `none` 一个实现，上面已经 503 拦掉了。
        # 接上真 provider 时，这里把它换成"向量检索"：embed_query → 与向量存储做相似度，
        # 得到的 (segment_id, similarity) 填进 vector_rank / vector_scores。
        # 注意**候选集仍必须是 `rows`**（可见集合），不能另起一份全量向量 ——
        # 那正是 §4.2 禁止的"先全量检索再过滤"。
        raise not_configured(
            "向量检索通道尚未实现（向量存储与 embedding provider 都还没接）", error="vector_not_implemented"
        )

    ranked = _merge(mode, bm25_rank, vector_rank, bm25_scores, vector_scores, top_k, settings)
    segments = [
        _to_segment(by_id[segment_id], score, bm25_scores.get(segment_id), vector_scores.get(segment_id), None)
        for segment_id, score in ranked
        if segment_id in by_id
    ]

    if req.enableRerank:
        # 精排需要 rerank 模型（本轮没有）。**不假装做过** —— rerankScore 保持 null，
        # 只记一条 WARN。选 WARN 而不是 400 是因为精排属于可选增强：
        # 报错会让 Java 的检索调试页一勾选就失败，而排序其实仍然是可用的（只是没精排）。
        logger.warning(
            "enableRerank=true 但本服务未接精排模型，rerankScore 将为 null traceId=%s", tracing.current()
        )

    cost_ms = _elapsed_ms(started)
    logger.info(
        "retrieve 完成 traceId=%s mode=%s topK=%d 候选=%d 命中=%d costMs=%d",
        tracing.current(), mode, top_k, len(rows), len(segments), cost_ms,
    )
    return RetrieveResp(segments=segments, costMs=cost_ms)


# ------------------------------------------------------------------ 融合

def _merge(
    mode: str,
    bm25_rank: Sequence[str],
    vector_rank: Sequence[str],
    bm25_scores: dict[str, float],
    vector_scores: dict[str, float],
    top_k: int,
    settings: Settings,
) -> list[tuple[str, float]]:
    """按模式把各通道的排名合成一个有序结果 `[(segment_id, score)]`。

    - `bm25`：直接用 BM25 分（归一化到 0~1）
    - `hybrid`：RRF 融合两条通道的**排名**，再归一化

    **为什么融合用排名而不是分数**：BM25 分与余弦相似度量纲完全不同
    （前者无上界、随语料变化，后者在 0~1），直接把分数相加等于让量纲大的那条
    通道说话 —— 而这会随语料规模漂移（今天 BM25 分是 3.7，明天同样的问句是 8.2）。
    RRF 只用"排第几"，天然免疫量纲问题，这也是它在混合检索里几乎成为默认做法的原因。
    """
    if mode == "bm25":
        pairs = [(segment_id, score) for segment_id, score in bm25_scores.items()]
        normalized = bm25.normalize_scores(pairs)
        merged = [(segment_id, normalized.get(segment_id, 0.0)) for segment_id, _ in pairs]
        merged.sort(key=lambda item: (-item[1], item[0]))
        return merged[:top_k]

    # hybrid
    fused: dict[str, float] = {}
    for ranked in (bm25_rank, vector_rank):
        for rank, segment_id in enumerate(ranked, start=1):
            fused[segment_id] = fused.get(segment_id, 0.0) + 1.0 / (RRF_K + rank)
    # RRF 的原始分很小（1/61 ≈ 0.016），Java 侧 top_score 要落在 0~1 且可读，
    # 所以再做一次 min-max 归一化 —— 注意它只改变刻度，不改变排序。
    pairs = list(fused.items())
    normalized = bm25.normalize_scores(pairs)
    merged = [(segment_id, normalized.get(segment_id, 0.0)) for segment_id, _ in pairs]
    merged.sort(key=lambda item: (-item[1], item[0]))
    return merged[:top_k]


def _to_segment(
    row: Any,
    score: float | None,
    bm25_score: float | None,
    vector_score: float | None,
    rerank_score: float | None,
) -> Segment:
    return Segment(
        segmentId=row["segment_id"],
        docId=row["doc_id"],
        docTitle=row["doc_title"],
        headingPath=row["heading_path"],
        pageNo=row["page_no"],
        content=row["content"],
        score=score,
        # bm25Score 给**原始分**（不归一化）：它的用途是排查"这个词为什么没召回"，
        # 需要能跨查询比较原始量级；归一化后的值已经体现在 score 里了。
        bm25Score=bm25_score,
        vectorScore=vector_score,
        rerankScore=rerank_score,
    )


# ------------------------------------------------------------------ 小工具

def _normalize_mode(raw: str | None) -> str:
    if raw is None or not str(raw).strip():
        return DEFAULT_MODE
    value = str(raw).strip().lower()
    if value not in SUPPORTED_MODES:
        raise bad_request(
            f"retrievalMode 只能是 {' 或 '.join(SUPPORTED_MODES)}，收到 {raw!r}"
        )
    return value


def _dedupe(values: Iterable[str] | None) -> list[str]:
    """去重且**保留调用方给的顺序**（与 Java 侧 `effectiveKbIds` 同一取舍）：
    顺序不影响结果，但保持它能让"我传了 3 个、回显还是那 3 个的次序"可核对。"""
    if not values:
        return []
    return [value for value in dict.fromkeys(str(item).strip() for item in values) if value]


def _elapsed_ms(started: float) -> int:
    return int((time.perf_counter() - started) * 1000)
