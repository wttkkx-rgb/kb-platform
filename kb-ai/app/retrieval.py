"""检索核心 —— `/ai/retrieve` 与 `/ai/chat` 共用的一份。

【为什么必须抽出来，而不是让 chat 自己再写一遍】
两个入口要守的规则完全一样（权限过滤落在候选集、空范围 fail-closed、
没有的能力报 503、融合用排名不用分数）。抄第二份的代价不是"多写几行"，
而是**两份会漂移**：某天有人在 chat 那条路上补了一个边界判断、忘了 retrieve 那条，
于是同一个问句"直连 kb-ai 是一个结果、经 Java 打问答是另一个结果"——
而这类不一致不会有任何报错，只会让调试页和问答页对不上。

【本模块要守住的三条（原 api/retrieve.py 的模块注释，随代码一起搬过来）】
  1. **权限过滤在候选集构建时就完成**，不是拿到结果再筛（§4.2 的硬性要求）。
     落在代码上就是：`db.visible_rows(...)` 先按 `kbIds` + `deptIds` 取出可见集合，
     BM25 索引**只建在这个集合上**。详见 app/store/bm25.py 的模块注释
     （那里解释了为什么"全库索引 + 事后筛"连打分都是错的：IDF 是语料统计量）。
  2. **空范围 fail-closed**：`kbIds` 为空就返回空结果，绝不"当成不过滤"往下走。
     这个判断与 Java 侧 `ChatProxyServiceImpl` 的短路是同一口径的两道防线。
  3. **没有的能力就报错，不降级**。embedding 没接 → `vector` / `hybrid` 返回 503，
     而不是悄悄用 BM25 顶替 —— 后者会让"我要的是混合检索，为什么结果这么差"
     变成一个查不出来的问题。
     注意这条约束的是**调用方点名要了某个模式**的情形；`auto` / 不传模式是另一回事，
     由本服务按能力挑（`_auto_mode()`，待定项 ⑮ 的方案 B）。
"""

from __future__ import annotations

import logging
import time
from dataclasses import dataclass, field
from typing import Any, Iterable, Sequence

from . import tracing
from .config import Settings
from .embedding import EmbeddingProvider, build_provider
from .errors import bad_request, not_configured
from .schemas import Segment
from .store import bm25, db, vector as vector_store

logger = logging.getLogger(__name__)


#: 真正下到检索通道的具体模式。
#: `bm25` 是纯关键词通道，**不需要 embedding**；
#: `vector` / `hybrid` 需要 embedding provider（未配置时 503，**不降级**）。
SUPPORTED_MODES = ("bm25", "vector", "hybrid")

#: §3.6.5 给前端的"让服务端挑"。**它是契约层的值，不是检索通道**。
AUTO_MODE = "auto"

#: 契约层接受的全部取值 = `auto` + 三个具体模式。
ACCEPTED_MODES = (AUTO_MODE,) + SUPPORTED_MODES

#: `auto` 解析出的"能力齐了之后想走的那条"：混合检索是效果上界。
AUTO_TARGET_MODE = "hybrid"

#: `auto` 在**当前能力**下的落点。见 `_auto_mode()`。
AUTO_FALLBACK_MODE = "bm25"

#: RRF（Reciprocal Rank Fusion）的平滑常数。60 是原论文给的经典值：
#: 它决定了"第 1 名比第 2 名多值多少分"，值越小越看重头部。
RRF_K = 60

#: `enableRerank=true` 时粗排进精排池的大小。契约 §3.5.1 写的是"粗排 50 → 精排 5"；
#: 这里按 top_k 放大、下限 50 —— 精排池太小会重蹈"只取 top_k 时另一条通道的好片段
#: 直接出局"的覆辙（见 `_wide` 的同款理由）。
RERANK_POOL_FACTOR = 6
RERANK_POOL_MIN = 50


@dataclass(frozen=True)
class SearchResult:
    """一次检索的结果。

    带上 `candidates` 与 `mode` 是为了让调用方能**如实**记日志/回显 ——
    "候选集 0 条"与"候选集 3 条但一个都没命中"是完全不同的两个问题，
    而只看 `segments` 是区分不出来的。
    """

    segments: list[Segment] = field(default_factory=list)
    candidates: int = 0
    mode: str = AUTO_TARGET_MODE
    cost_ms: int = 0


def search(
    settings: Settings,
    *,
    question: str,
    dept_ids: Sequence[str],
    kb_ids: Sequence[str],
    top_k: int,
    mode: str | None,
    enable_rerank: bool = False,
) -> SearchResult:
    """`/ai` 两个入口共用的检索。失败一律抛 `ApiError`（400 / 503）。"""
    started = time.perf_counter()

    question = (question or "").strip()
    if not question:
        raise bad_request("question 不能为空")

    # 模式解析必须先拿到 provider：`auto` 的落点取决于"本机有没有 embedding"。
    # 这是待定项 ⑮ 的定案（方案 B）—— 详见 `_auto_mode()`。
    provider = build_provider(settings)
    normalized_mode = _resolve_mode(mode, provider)

    dept_ids = dedupe(dept_ids)
    kb_ids = dedupe(kb_ids)

    if not dept_ids:
        # pydantic 的 min_length=1 已经挡了空列表，这里是防"全是空白字符串"那种形态。
        raise bad_request("deptIds 不能为空 —— 权限过滤依赖它，空集合无法保证只召回该看的切片")

    if normalized_mode in ("vector", "hybrid") and not provider.configured:
        # 503（不是 400）：请求本身没问题，是本服务当下没有这个能力。
        # 消息里说明"不是故障"以及"怎么才能用上"，避免排查的人去翻 Java 代码。
        raise not_configured(
            f"retrievalMode={normalized_mode} 需要 embedding，但当前 KB_AI_EMBEDDING_PROVIDER=none。"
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
        return SearchResult(segments=[], candidates=0, mode=normalized_mode, cost_ms=_elapsed_ms(started))

    # ---- 候选集：权限过滤在这里生效 ----
    rows = db.visible_rows(settings.db_path, dept_ids, kb_ids)
    by_id: dict[str, Any] = {row["segment_id"]: row for row in rows}
    logger.debug(
        "search 候选集 traceId=%s mode=%s deptIds=%s kbIds=%s candidates=%d",
        tracing.current(), normalized_mode, dept_ids, kb_ids, len(rows),
    )

    bm25_scores: dict[str, float] = {}
    vector_scores: dict[str, float] = {}
    bm25_rank: list[str] = []
    vector_rank: list[str] = []

    # 精排池：enable_rerank 时粗排要吐出一批候选供精排重排（契约"粗排 50 → 精排 5"），
    # 不用精排时粗排直接吐 top_k。
    coarse_limit = _rerank_pool_size(top_k) if enable_rerank else top_k
    channel_limit = max(_wide(top_k), coarse_limit)

    if normalized_mode in ("bm25", "hybrid") and rows:
        index = bm25.load_index(rows, settings)
        if index is not None:
            pairs = index.top(question, channel_limit)
            bm25_rank = [segment_id for segment_id, _ in pairs]
            bm25_scores = {segment_id: score for segment_id, score in pairs}

    if normalized_mode in ("vector", "hybrid") and rows:
        # 向量通道：把查询向量化，在**可见候选集 `rows`** 上做余弦相似度。
        # 候选集仍是 `rows`（可见集合），不能另起一份全量向量 —— 那正是
        # §4.2 禁止的"先全量检索再过滤"。`vector_store.rank` 只挑 `vector`
        # 非空的切片（embedding 未配置时期建的就没有向量），自动跳过。
        query_vector = provider.embed_query(question)
        pairs = vector_store.rank(rows, query_vector, channel_limit)
        vector_rank = [segment_id for segment_id, _ in pairs]
        vector_scores = {segment_id: score for segment_id, score in pairs}

    ranked = _merge(normalized_mode, bm25_rank, vector_rank, bm25_scores, vector_scores, coarse_limit)

    rerank_scores: dict[str, float] = {}
    if enable_rerank:
        ranked, rerank_scores = _rerank(normalized_mode, provider, rows, question, ranked)
        ranked = ranked[:top_k]

    segments = [
        _to_segment(
            by_id[segment_id], score, bm25_scores.get(segment_id),
            vector_scores.get(segment_id), rerank_scores.get(segment_id),
        )
        for segment_id, score in ranked
        if segment_id in by_id
    ]

    return SearchResult(
        segments=segments,
        candidates=len(rows),
        mode=normalized_mode,
        cost_ms=_elapsed_ms(started),
    )


# ------------------------------------------------------------------ 精排（rerank）

def _rerank_pool_size(top_k: int) -> int:
    """精排池大小：{@value #RERANK_POOL_MIN} 与 top_k 的 {@value #RERANK_POOL_FACTOR} 倍取大。

    契约 §3.6.5 的"粗排 50 → 精排 5"是固定的 50；这里把池子放开到至少 50，
    是给"topK 被调用方调大"留的余量 —— 池子比粗排结果还小的时候精排无从谈起。
    """
    return max(top_k * RERANK_POOL_FACTOR, RERANK_POOL_MIN)


def _rerank(
    mode: str,
    provider: EmbeddingProvider,
    rows: Sequence[Any],
    question: str,
    coarse: list[tuple[str, float]],
) -> tuple[list[tuple[str, float]], dict[str, float]]:
    """对粗排进池的候选做**余弦重排**，返回 `(新排序, {segment_id: rerank 分})`。

    【这是"精排"吗 —— 诚实边界】
    真·交叉编码器（cross-encoder）把「问题 + 段落」拼成一条输入、由专门训练的
    rerank 模型打相关分；它需要 torch / onnx 那样的重依赖，本服务刻意不引
    （见 requirements.txt 头注）。这里用的是已有 embedding 模型对 query 与候选块
    **独立编码再算余弦**：独立的语义打分能把"BM25 词面命中、语义无关"的候选
    踢下去 —— 比 RRF 更贴近语义相关性，但**弱于交叉编码器**。
    这个边界写在这里并在 README 标注，不假装自己做了 cross-encoder。

    【为什么 hybrid 也要重算一遍而不是复用 vector_scores】
    精排池是两条通道融合后的集合，其成员不一定都在 vector_rank 里出现过
    （BM25 独有命中的候选没有向量分）。对池内候选统一算一次余弦，才能保证
    每个候选都有可比的分。候选块没有向量（embedding 未配置时期建的）时拿不到
    余弦，垫到末尾 —— 有分可比的优先，无分的不是"不该进结果"。
    """
    if mode == "bm25" and not provider.configured:
        # bm25 是纯关键词通道，独立的精排依赖 embedding 能力。
        # 与"点名的能力没有就 503"不同：enableRerank 是可选增强（§3.6.5），
        # 精排不了时排序仍可用 —— 记 WARN、rerankScore 保持 null，不报错。
        logger.warning(
            "enableRerank=true 但当前 embedding 未配置（mode=bm25），"
            "rerankScore 将为 null traceId=%s", tracing.current(),
        )
        return coarse, {}

    if not coarse:
        return coarse, {}

    pool_ids = {segment_id for segment_id, _ in coarse}
    pool_rows = [row for row in rows if row["segment_id"] in pool_ids]
    if not pool_rows:
        return coarse, {}

    # 精排对候选块做一次独立余弦（openai 兼容 provider 也会把 [query, chunk]
    # 同时编码 —— provider 实现里 embed_query 与 embed_documents 通常同一个模型）。
    query_vector = provider.embed_query(question)
    scored = dict(vector_store.rank(pool_rows, query_vector, len(pool_rows)))

    reranked: list[tuple[str, float]] = []
    for segment_id, _ in coarse:
        if segment_id in scored:
            reranked.append((segment_id, scored.get(segment_id, 0.0)))
    reranked.sort(key=lambda item: (-item[1], item[0]))
    # 无向量的候选垫底，保持粗排相对次序
    for segment_id, _ in coarse:
        if segment_id not in scored:
            reranked.append((segment_id, 0.0))

    return reranked, scored


# ------------------------------------------------------------------ 检索通道合并

def _wide(top_k: int) -> int:
    """融合前每条通道各取多少候选。

    取 `top_k` 的 3 倍、至少 20：只取 `top_k` 的话，一个"在 BM25 里排第 15"的
    好片段会因为另一条通道没召回它就彻底出局 —— 而融合的意义正是把
    "两条通道各看上一眼"的东西捞回来。
    """
    return max(top_k * 3, 20)


def _merge(
    mode: str,
    bm25_rank: Sequence[str],
    vector_rank: Sequence[str],
    bm25_scores: dict[str, float],
    vector_scores: dict[str, float],
    top_k: int,
) -> list[tuple[str, float]]:
    """按模式把各通道的排名合成一个有序结果 `[(segment_id, score)]`。

    - `bm25`：直接用 BM25 分（归一化到 0~1）
    - `vector`：余弦相似度截断到 [0,1] 当 score（**不归一化**，见下）
    - `hybrid`：RRF 融合两条通道的**排名**，再归一化

    **为什么融合用排名而不是分数**：BM25 分与余弦相似度量纲完全不同
    （前者无上界、随语料变化，后者在 0~1），直接把分数相加等于让量纲大的那条
    通道说话 —— 而这会随语料规模漂移（今天 BM25 分是 3.7，明天同样的问句是 8.2）。
    RRF 只用"排第几"，天然免疫量纲问题，这也是它在混合检索里几乎成为默认做法的原因。

    **为什么 vector 不归一化而 bm25 归一化**：余弦本身就是 0~1 的绝对相似度，
    跨查询可比；再做 min-max 反而把"这一批都不太像"映射成 1.0，丢掉语义
    （详见 app/store/vector.py 的模块注释）。
    """
    if mode == "bm25":
        pairs = [(segment_id, score) for segment_id, score in bm25_scores.items()]
        normalized = bm25.normalize_scores(pairs)
        merged = [(segment_id, normalized.get(segment_id, 0.0)) for segment_id, _ in pairs]
        merged.sort(key=lambda item: (-item[1], item[0]))
        return merged[:top_k]

    if mode == "vector":
        pairs = [
            (segment_id, max(0.0, min(1.0, score)))
            for segment_id, score in vector_scores.items()
        ]
        pairs.sort(key=lambda item: (-item[1], item[0]))
        return pairs[:top_k]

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


# ------------------------------------------------------------------ 契约层的输入归一化

def _resolve_mode(raw: str | None, provider: EmbeddingProvider) -> str:
    """把契约层的 `retrievalMode` 解析成一个**具体通道**。

    【为什么 `auto` 由本服务挑，而不是让 Java 挑 —— 待定项 ⑮ 的定案】
    上一轮的实现是：Java 收到 `auto` 就不下发这个字段，kb-ai 用写死的默认值
    `hybrid`。后果是**本机必然 40002**：没接 embedding 时 `hybrid` 在检索那一步就 503，
    于是"经 Java 的问答"连拒答流都产不出来，演示与验收都只能停在错误分支上。
    根因不是哪边写错了，而是**"挑"这件事被放在了一个不知道能力的地方** ——
    Java 不知道 kb-ai 有没有向量检索（那是本服务的部署事实），它只能猜。

    所以现在：`auto`（以及**不传**，语义相同）在这里按能力挑 —— 有能力走混合，
    没能力走 bm25。**这不违反"没有的能力就报错、不降级"那条**：那条约束的是
    *调用方点名要了某个模式* 的情形（`vector` / `hybrid` 仍然 503）。
    `auto` 的语义本来就是"我不管你怎么做"，它挑一个当前能力下能真的跑通的路
    才是诚实的；在 `auto` 上抛 503 等于把"我懒得挑"翻译成"不可用"。

    【为什么把 `auto` 也收进白名单（上一轮是 400）】
    上一轮的注释写的是"`auto` 由 Java 解析成具体模式再传下来"，而 Java 的实际做法是
    *省略这个字段* —— 注释与代码当时就不一致，只是没人对账。
    现在两边统一到一句话：**`auto` 是合法值，落到这里按能力挑**。
    Java 的 §3.6.6（检索调试）白名单仍然只有 `vector` / `hybrid`，那是 Java 对浏览器
    的接口面，与这里无关；它若哪天把 `auto` 放行，本服务也能给出合理反应而不是 400。
    """
    if raw is None or not str(raw).strip():
        return _auto_mode(provider)

    value = str(raw).strip().lower()
    if value not in ACCEPTED_MODES:
        raise bad_request(
            f"retrievalMode 只能是 {' 或 '.join(ACCEPTED_MODES)}，收到 {raw!r}"
        )
    if value == AUTO_MODE:
        return _auto_mode(provider)
    return value


def _auto_mode(provider: EmbeddingProvider) -> str:
    """`auto` 的落点：**按当前部署能力挑**，并把"挑了哪条、为什么"记进日志。

    为什么要记这一条日志：解析结果会体现在 `SearchResult.mode` 上（`mode=bm25`），
    但那只回答了"最后用了什么"，答不了"我明明说的是 auto，怎么变成 bm25 了"。
    而这句话正是排查"换台机器结果不一样"时要问的。

    接上 embedding 之后这里会自动变成 `hybrid`，**不需要改任何调用方** ——
    这也正是把挑的责任放在本服务的好处。
    """
    if provider.configured:
        return AUTO_TARGET_MODE
    logger.info(
        "retrievalMode=auto 解析为 %s：当前 embedding=%s（未配置向量检索），"
        "hybrid 在此能力下会 503，故走唯一能真跑通的通道 traceId=%s",
        AUTO_FALLBACK_MODE, provider.name, tracing.current(),
    )
    return AUTO_FALLBACK_MODE


def dedupe(values: Iterable[str] | None) -> list[str]:
    """去重且**保留调用方给的顺序**（与 Java 侧 `effectiveKbIds` 同一取舍）：
    顺序不影响结果，但保持它能让"我传了 3 个、回显还是那 3 个的次序"可核对。"""
    if not values:
        return []
    return [value for value in dict.fromkeys(str(item).strip() for item in values) if value]


def _elapsed_ms(started: float) -> int:
    return int((time.perf_counter() - started) * 1000)
