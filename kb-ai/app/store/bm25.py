"""BM25 检索，**在可见子集上**做。

【为什么不是"建一份全库索引、查询时把不该看的丢掉"】
§4.2 的硬性要求是「权限过滤必须落在向量检索层」，并列出了反面写法：
「不能先全量检索再在 Java 侧过滤——那已经泄漏了」。BM25 这条通道同理，
而且理由比"泄漏内容"更硬一层：

  1. **内容层面**：不该看的片段会先进内存、进中间数据结构、进日志（打点时会记 top score）。
  2. **打分层面（这条才是关键）**：BM25 的 IDF 是**语料统计量** ——
     某个词在多少篇文档里出现过。如果索引建在全库上，那么"只有别的部门才有的词"
     会把 IDF 压低，从而**改变可见文档的得分与排序**。
     这不是洁癖：同样的两个可见片段，全库索引与可见子集索引给出的分数不同，
     甚至先后顺序都会变。也就是说，权限过滤不是"事后丢掉几条"就能等价的东西。

所以这里固定成两步：**先筛可见候选集，再在候选集上建索引**。

【为什么不用 rank_bm25，而是自己算】
原先是 `rank_bm25.BM25Okapi`。它在**候选集很小或某个词出现在全部候选文档里**时
会给出负分，而这两种情况在我们这里是常例不是特例 —— 候选集就是"一个部门能看到的切片"，
同一个词（"年假"、"报销"）出现在该部门全部文档里太正常了。

实测（`jieba` 分词后，查询与文档同文）：

| 语料 | BM25Okapi 分数 |
|-|-|
| N=1 | -1.9226 |
| N=2，两篇相同 | -2.8165 / -2.8165 |
| N=2，一篇命中一篇不命中 | -0.0254（命中）/ -0.02（**不命中**） |

根因是它的 IDF 取了 `ln((N - df + 0.5) / (df + 0.5))`：`df == N` 时为负，
而它的兜底 `epsilon * average_idf` 在 `average_idf` 本身为负时**兜出来还是负的**。
后果不只是"分数难看"，而是**排序倒挂** —— 最后一行的命中文档反而排在不命中之后
（因为查询词带着负 IDF，命中的词越多、扣得越狠）。

这里改用 Lucene / Elasticsearch 那条口径：

    IDF(t) = ln(1 + (N - n(t) + 0.5) / (n(t) + 0.5))

恒为正（`n(t) == N` 时是 `ln(1 + 0.5/(N+0.5)) > 0`），因此
"一个查询词都没命中的文档"分数恰好是 0，`score > 0` 才是可靠的召回判据。
同一份实测数据在新口径下：N=1 → 1.7261；N=2 同文 → 1.0939/1.0939；
N=2 一命中一不命中 → 4.7933（命中）/ 0.0（不命中，不入选）。

顺带也去掉了那个依赖（`rank_bm25` 0.2.2 之后没再发版）。

【性能：jieba 分词才是瓶颈，不是 BM25】
BM25 的构建只是统计词频，很轻；真正贵的是 jieba 对每条切片分词。
所以缓存的是**分词结果**（按 segment_id），而不是整个索引 ——
这样 ingest 新文档后，旧切片的分词可以复用，新切片补算即可，
也不存在"缓存了一份过期的索引"这种问题（索引每次都按当前候选集现建）。

缓存有上限（LRU），超了淘汰最久未用的：切片正文的 token 列表比正文本身还大
（中文分词后 token 数 ≈ 字数），不封顶会一直涨。
"""

from __future__ import annotations

import logging
import math
from collections import Counter, OrderedDict
from threading import Lock
from typing import Any, Iterable, Sequence

import jieba

from ..config import Settings

logger = logging.getLogger(__name__)


class _TokenCache:
    """segment_id → (正文, 分词结果) 的 LRU 缓存，命中时核对正文快照。"""

    def __init__(self, max_entries: int) -> None:
        self._max = max(1, max_entries)
        self._data: OrderedDict[str, tuple[str, list[str]]] = OrderedDict()
        self._lock = Lock()

    def get_or_compute(self, segment_id: str, text: str) -> list[str]:
        with self._lock:
            cached = self._data.get(segment_id)
            if cached is not None and cached[0] == text:
                self._data.move_to_end(segment_id)
                return cached[1]
        tokens = tokenize(text)
        # 旧读快照可能在写库/失效之后才完成分词。保留正文并在命中时比较，
        # 即使它晚到覆盖缓存，新读也不会复用旧 token；分词本身不占用缓存锁。
        with self._lock:
            self._data[segment_id] = (text, tokens)
            self._data.move_to_end(segment_id)
            if len(self._data) > self._max:
                self._data.popitem(last=False)
        return tokens

    def invalidate(self, segment_id: str) -> None:
        with self._lock:
            self._data.pop(segment_id, None)

    def clear(self) -> None:
        with self._lock:
            self._data.clear()

    def __len__(self) -> int:
        with self._lock:
            return len(self._data)


# 词项缓存条数上限。按平均每片 500 字 ≈ 350 个 token 估，20000 条约几十 MB。
_TOKEN_CACHE_MAX = 20_000
_token_cache = _TokenCache(_TOKEN_CACHE_MAX)


def tokenize(text: str) -> list[str]:
    """中文分词。

    用 `jieba.lcut` 的**精确模式**而不是搜索引擎模式（`cut_for_search`）：
    BM25 要的是"索引词"，切得太碎会让同一个词在查询与文档里
    匹配不上（比如"知识库"被切成"知识/库"，而查询切出的是"知识库"）。
    不用 `cut_all`（全模式）也是同一理由 —— 它会产出大量无意义的重叠词。

    **纯标点词项要丢掉**：jieba 会把 `。，：、` 单独切出来当 token，
    而"两个句子都以句号结尾"就成了它们之间的一个共同词项 —— 于是
    任何一篇带句号的文档都能从任意一句带句号的提问里拿到正分被召回。
    实测（查询"员工每年享有五天年假。"、候选含一篇不相关的报销流程文档）：
    保留标点时那篇不相关文档得 **0.163** 分并被召回，丢掉标点后是 **0.0**（不入选）。
    这直接决定 `hit` 有没有意义（§3.7.2 的命中率拿它算）。

    判据用"**至少含一个字母/数字/汉字**"（`str.isalnum()`，汉字算字母），
    而不是枚举标点表 —— 后者永远漏（全角、半角、中文省略号…）。
    """
    tokens = [token.strip().lower() for token in jieba.lcut(text or "")]
    return [token for token in tokens if any(char.isalnum() for char in token)]


def load_index(rows: Sequence[Any], settings: Settings) -> "Bm25Index | None":
    """用给定的可见候选集建一个索引。候选集为空返回 None（不建空索引）。"""
    if not rows:
        return None

    segment_ids: list[str] = []
    corpus: list[list[str]] = []
    for row in rows:
        segment_id = row["segment_id"]
        segment_ids.append(segment_id)
        corpus.append(_token_cache.get_or_compute(segment_id, row["content"]))

    if not any(corpus):  # 所有切片都切不出词（纯符号/空白文档）
        return None

    return Bm25Index(
        segment_ids=segment_ids,
        corpus=corpus,
        k1=settings.bm25_k1,
        b=settings.bm25_b,
    )


class Bm25Index:
    """一份按可见候选集建好的索引。生命周期只到本次请求结束。

    统计量（文档频率、平均长度）在构造时算一次，之后 `top()` 可反复调用。
    """

    def __init__(
        self,
        segment_ids: Sequence[str],
        corpus: Sequence[list[str]],
        k1: float,
        b: float,
    ) -> None:
        self.segment_ids = list(segment_ids)
        self._k1 = k1
        self._b = b

        self._term_freqs: list[Counter[str]] = [Counter(tokens) for tokens in corpus]
        self._lengths = [len(tokens) for tokens in corpus]
        total = sum(self._lengths)
        # 除零防护：`load_index` 已保证至少有一篇非空，所以这里只兜底。
        self._avgdl = (total / len(self._lengths)) if total else 1.0
        self._idf = self._compute_idf(corpus)

    def _compute_idf(self, corpus: Sequence[list[str]]) -> dict[str, float]:
        """Lucene 口径的 IDF，**恒为正**（见模块注释里的实测对比）。"""
        doc_count = len(corpus)
        doc_freq: Counter[str] = Counter()
        for tokens in corpus:
            doc_freq.update(set(tokens))
        return {
            term: math.log(1.0 + (doc_count - freq + 0.5) / (freq + 0.5))
            for term, freq in doc_freq.items()
        }

    def scores(self, question: str) -> list[float]:
        """返回与 `self.segment_ids` **等长、同序**的分数。

        `0.0` 表示"这篇切片一个查询词都没有"（因此在 `top()` 里会被排除），
        而不是"算不出来"。上层据此把"没命中"和"检索失败"分开
        （前者返回空列表 + 200，后者抛错）。

        query 里的重复词只算一次：BM25 是对"查询词表"求和（Lucene 的 qtf 另算），
        重复计入等于给重复写的那个词偷偷加权。
        """
        query_terms = sorted(set(tokenize(question)))
        if not query_terms:
            return [0.0] * len(self.segment_ids)

        scores: list[float] = []
        for term_freq, length in zip(self._term_freqs, self._lengths):
            score = 0.0
            # 归一化长度因子：长文档命中同一个词，贡献要小一些（b 控制这个惩罚的强度）
            length_factor = self._k1 * (1.0 - self._b + self._b * length / self._avgdl)
            for term in query_terms:
                freq = term_freq.get(term)
                if not freq:
                    continue
                score += self._idf[term] * (freq * (self._k1 + 1.0)) / (freq + length_factor)
            scores.append(score)
        return scores

    def top(self, question: str, top_k: int) -> list[tuple[str, float]]:
        """取分数最高的 top_k 条，**分数为 0 的不要**。

        IDF 恒为正，所以分数为 0 与"一个查询词都没命中"是等价的 ——
        把它们当召回结果会得到一堆不相关的片段，而 `hit` 的真假也就失去了意义
        （§3.7.2 拿它算命中率）。

        排序键带 `segment_id` 兜底：分数并列时（很常见，比如都只命中一个词）
        次序必须稳定，否则同一份数据两次查询会给出不同的 top_k —— 无法复现。
        """
        scored = [
            (segment_id, score)
            for segment_id, score in zip(self.segment_ids, self.scores(question))
            if score > 0.0
        ]
        scored.sort(key=lambda item: (-item[1], item[0]))
        return scored[:top_k]

    @property
    def size(self) -> int:
        return len(self.segment_ids)


def normalize_scores(pairs: Sequence[tuple[str, float]]) -> dict[str, float]:
    """把 BM25 原始分映射到 0~1。

    【为什么要归一化】BM25 的分数没有上界（随语料长度变化），
    而 Java 侧 `ai_retrieval_log.top_score` 是 `DECIMAL(6,5)`（只能是 0~1），
    `#37` 落库时超范围会被丢成 NULL（见 `RetrievalLogReq` 的注释）。
    更实际的理由是：RAG 的拒答阈值需要一个跨问句可比的分量，
    而"这个问句的 BM25 原始分 3.7"在不同语料下含义完全不同。

    用 min-max 归一到 [0,1]。全部同分时统一给 1.0（而不是除零）——
    那表示"这些是本次语料里最相关的"，虽然区分度为零，但不该崩。
    """
    if not pairs:
        return {}
    values = [score for _, score in pairs]
    lowest, highest = min(values), max(values)
    if math.isclose(highest, lowest):
        return {segment_id: 1.0 for segment_id, _ in pairs}
    span = highest - lowest
    return {segment_id: (score - lowest) / span for segment_id, score in pairs}


def invalidate(segment_ids: Iterable[str]) -> None:
    """切片被覆盖/删除时调用，丢掉它们的分词缓存。"""
    for segment_id in segment_ids:
        _token_cache.invalidate(segment_id)


def clear() -> None:
    """清空分词缓存。测试用，以及"数据被整体重置"之后用。"""
    _token_cache.clear()


def cache_size() -> int:
    return len(_token_cache)
