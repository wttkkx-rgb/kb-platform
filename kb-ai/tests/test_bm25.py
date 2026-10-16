"""BM25 打分本体：IDF 口径、召回判据、排序稳定性。

【这个文件为什么存在】
`app/store/bm25.py` 里原先用的是 `rank_bm25.BM25Okapi`，它在"某个查询词出现在
**全部**候选文档里"时给出**负分**，而这是我们的常态（候选集 = 一个部门的切片）。
后果不是"分数难看"，而是**排序倒挂**：命中的词越多、被负 IDF 扣得越狠。

本文件的每一条断言都对应那次修复的一个侧面。判断它们值不值钱的判据是
**拿旧实现（或改坏一处）跑一遍必须变红** —— 只在修复后才绿的断言才是证据，
否则它只是一句注释。为此每条都带了"如果把它改坏会怎样"的说明。
"""

from __future__ import annotations

import pytest

from app.store import bm25

# 同一个查询文本用在多条用例里 —— 关键词就是"年假"，用来观察"词出现在所有候选里"那种形态。
_QUESTION = "员工每年享有五天年假。"
_HR = "员工每年享有五天年假，工作满三年后增加到十天。"
_FIN = "报销流程：登录系统后提交发票照片，财务在三个工作日内审批。"


def _index(texts: list[str], k1: float = 1.5, b: float = 0.75) -> bm25.Bm25Index:
    return bm25.Bm25Index(
        segment_ids=[f"seg-{n}" for n in range(len(texts))],
        corpus=[bm25.tokenize(text) for text in texts],
        k1=k1,
        b=b,
    )


def test_idf_is_always_positive():
    """IDF 恒为正 —— 这是"分数为 0 ⟺ 一个词都没命中"能成立的前提。

    改坏方式：把 IDF 换回 `ln((N-df+0.5)/(df+0.5))`（rank_bm25 那条），
    当 `df == N` 时它 < 0，本断言立刻红。
    """
    index = _index([_HR, _HR, _FIN])
    assert index._idf, "词表不该为空"
    assert all(value > 0 for value in index._idf.values()), index._idf


def test_common_term_across_all_candidates_still_recalls():
    """★ 查询词出现在**全部**候选文档里时，仍然必须召回。

    这是旧实现在小语料上翻车的直接形态：N=1 时旧口径给 -1.9226，
    被 `score > 0` 全滤掉 → 检索结果为空，而界面上看不出任何异常。
    改坏方式：把 IDF 的 `ln(1 + ...)` 去掉那个 `1 +`，本断言变红（分数变负）。
    """
    index = _index([_HR])  # 候选集里只有一篇，且它就是答案
    top = index.top(_QUESTION, top_k=5)
    assert [segment_id for segment_id, _ in top] == ["seg-0"]
    assert top[0][1] > 0


def test_matching_document_outranks_non_matching_one():
    """★ 排序不许倒挂：命中更多词的那篇必须排在前面。

    旧口径下这两篇的分数是 -0.0254（命中）与 -0.02（**不命中**）——
    不命中的反而排第一，"最相关的结果排在最后"就是这么来的。
    改坏方式：IDF 变负，本断言变红。
    """
    index = _index([_HR, _FIN])
    top = index.top(_QUESTION, top_k=5)
    assert [segment_id for segment_id, _ in top] == ["seg-0"], "不相关的那篇不该出现在结果里"


def test_no_shared_term_scores_zero_and_is_not_recalled():
    """一个查询词都没命中的文档：分数恰好 0.0，且**不入选**。

    这条与 `test_no_hit_returns_empty_not_error`（HTTP 层）是同一件事的两层。
    入选了会让 `hit` 永远是 true，而 §3.7.2 的命中率正是拿 `hit` 算的。
    """
    index = _index([_FIN])
    assert index.scores("宇宙飞船的推进剂配方") == [0.0]
    assert index.top("宇宙飞船的推进剂配方", top_k=5) == []


def test_punctuation_only_token_is_dropped():
    """★ 纯标点不能当词项 —— 否则"都带句号"就成了共同词项。

    jieba 会把 `。` 单独切出来。留着它，任何一篇带句号的文档都能从任意一句
    带句号的提问里拿到正分被召回（实测那篇无关的报销文档因此得 0.163 分）。
    改坏方式：把 `any(char.isalnum() ...)` 换回 `not token.isspace()`，本断言变红。
    """
    # 注意 `年假` 被 jieba 精确模式切成了 `年` + `假`（它的默认词典如此）——
    # 这里照实测值写，不照"我以为"写。
    assert bm25.tokenize("年假有五天。") == ["年", "假", "有", "五天"]
    assert "。" not in bm25.tokenize("。，：、！？；")
    assert bm25.tokenize("。，：、！？；") == []


def test_punctuation_alone_does_not_create_a_match():
    """上一条的行为后果：只有标点相同的两段文本，互相不算命中。"""
    index = _index(["报销流程到此结束。"])
    assert index.top("年假有几天？", top_k=5) == []


def test_query_terms_are_deduplicated():
    """重复写的查询词只算一次。

    不这么做等于给重复出现的那个词偷偷加权（"年假 年假 报销"会变成偏心"年假"）。
    """
    index = _index([_HR, _FIN])
    once = index.scores(_QUESTION)
    thrice = index.scores(_QUESTION + "年假年假")
    assert once == pytest.approx(thrice, rel=1e-9)


def test_ties_are_broken_by_segment_id():
    """同分时按 segment_id 兜底排序 —— 否则同一份数据两次查询给出不同顺序。

    【容易写成假断言的地方】候选集里恰好已经是按 ID 升序时，
    就算排序键里没有 `segment_id`，稳定排序也会保持原顺序、断言照样绿。
    所以这里**故意把输入顺序倒过来**（seg-b 在前），让"兜底键是否存在"可被观测。
    """
    index = bm25.Bm25Index(
        segment_ids=["seg-b", "seg-a"],
        corpus=[bm25.tokenize(_HR), bm25.tokenize(_HR)],
        k1=1.5,
        b=0.75,
    )
    first = index.top(_QUESTION, top_k=5)
    second = index.top(_QUESTION, top_k=5)
    assert first == second, "两次查询必须给出同一顺序"
    assert [segment_id for segment_id, _ in first] == ["seg-a", "seg-b"], "同分时未按 segment_id 兜底"


def test_b_parameter_zero_removes_length_penalty():
    """`b=0` 关掉长度归一化：长文档命中同一个词不再被压。

    这条盯的是"参数真的被用上了"。若 `length_factor` 里漏了 `self._b`，
    `b=0` 与 `b=0.75` 会给出同样的分数，本断言变红。
    """
    long_doc = _HR + "补充说明：" + "无关内容。" * 20
    lenient = _index([_HR, long_doc], b=0.0)
    strict = _index([_HR, long_doc], b=0.75)
    lenient_ratio = lenient.scores(_QUESTION)[1] / lenient.scores(_QUESTION)[0]
    strict_ratio = strict.scores(_QUESTION)[1] / strict.scores(_QUESTION)[0]
    assert lenient_ratio > strict_ratio


def test_normalize_scores_maps_to_unit_interval():
    """归一化到 0~1（Java 侧 `top_score` 是 DECIMAL(6,5)，超范围会被丢成 NULL）。"""
    normalized = bm25.normalize_scores([("a", 4.0), ("b", 2.0), ("c", 6.0)])
    assert normalized == {"a": 0.5, "b": 0.0, "c": 1.0}

    # 全部同分时给 1.0 而不是除零崩掉
    assert bm25.normalize_scores([("a", 3.0), ("b", 3.0)]) == {"a": 1.0, "b": 1.0}
    assert bm25.normalize_scores([]) == {}
