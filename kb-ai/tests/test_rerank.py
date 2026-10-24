"""rerank（精排）行为 —— 2026-10-24 起 `enableRerank=true` 不再是"记一条 WARN 的空操作"。

实现口径（见 `app/retrieval.py::_rerank` 的诚实边界注释）：对粗排池内的候选用
embedding 做**独立余弦重排**（不是交叉编码器）。所以这里的断言落在三件事上：
  1. 精排能真的**翻案**：BM25 词面命中但语义不相关的候选，被语义更近的挤下去；
  2. `rerankScore` 有值且顺序按它降序；没有 embedding 能力时保持 null（可选增强不报错）；
  3. 无向量的候选拿不到余弦，垫到有分的后面（不是消失）。
"""

from __future__ import annotations

import pytest

from tests.conftest import insert_chunk


def _retrieve(client, **overrides):
    payload = {
        "question": "年假有几天",
        "deptIds": ["1001"],
        "kbIds": ["5001"],
        "topK": 5,
        "retrievalMode": "hybrid",
    }
    payload.update(overrides)
    return client.post("/ai/retrieve", json=payload)


def _patch_vector_provider(monkeypatch, query_vector):
    """与 test_retrieve_api 同款：embed_query 恒返回固定向量，
    configured=True —— 保证 auto/hybrid 走向量通道、精排有 embedding 可用。"""

    class _Ready:
        name = "stub"
        configured = True

        def embed_query(self, text):
            return query_vector

    monkeypatch.setattr("app.retrieval.build_provider", lambda _settings: _Ready())


def test_rerank_flips_a_bm25_winner(client, db_path, monkeypatch):
    """★ 精排的价值现场：RRF 把 BM25 冠军排第一，精排把它翻下来。

    构造：
      - seg-a：正文带查询词（BM25 强命中）、向量与 query 余弦只有 0.3 ——
        "词面像、语义一般"。
      - seg-b：正文**不含任何查询词**（连 BM25 榜单都进不了）、向量余弦 0.9 ——
        "词面空、语义极像"。
      RRF 只看排名：A 是 bm25 第 1 + vector 第 2，融合后 A 第一；
      精排按余弦重排：B(0.9) 应压过 A(0.3) 拿到第一。
    """
    # A 与 query 的余弦 = 0.3（[0.3, 0.9539, 0] 是单位向量）
    insert_chunk(db_path, "seg-a", content="年假有几天，怎么请假最快批下来？",
                 vector=[0.3, 0.953939, 0.0])
    # B 与 query 的余弦 = 0.9，正文刻意不含查询词 → bm25 榜单里没有它
    insert_chunk(db_path, "seg-b", content="关于带薪休息假期的天数问题。",
                 vector=[0.9, 0.43589, 0.0])
    _patch_vector_provider(monkeypatch, query_vector=[1.0, 0.0, 0.0])

    # 对照：不精排时 RRF 冠军是 A
    without = _retrieve(client, enableRerank=False).json()["segments"]
    assert [s["segmentId"] for s in without][0] == "seg-a"

    # 精排后 B 翻到第一：顺序 = 余弦降序，分数 = 余弦本身
    with_rerank = _retrieve(client, enableRerank=True).json()["segments"]
    assert [s["segmentId"] for s in with_rerank] == ["seg-b", "seg-a"]
    assert abs(with_rerank[0]["score"] - 0.9) < 1e-6
    assert abs(with_rerank[0]["rerankScore"] - 0.9) < 1e-6
    assert abs(with_rerank[1]["rerankScore"] - 0.3) < 1e-6


def test_rerank_score_follows_final_order(client, db_path, monkeypatch):
    """精排后的顺序 = rerankScore 降序（无向量的 None 垫底）。"""
    insert_chunk(db_path, "seg-lo", content="年假", vector=[0.5, 0.8660254037844386, 0.0])  # cos 0.5
    insert_chunk(db_path, "seg-hi", content="年假", vector=[0.8, 0.6, 0.0])              # cos 0.8
    _patch_vector_provider(monkeypatch, query_vector=[1.0, 0.0, 0.0])

    body = _retrieve(client, enableRerank=True, topK=10).json()
    segments = body["segments"]
    assert [s["segmentId"] for s in segments] == ["seg-hi", "seg-lo"]
    assert abs(segments[0]["rerankScore"] - 0.8) < 1e-6
    assert abs(segments[1]["rerankScore"] - 0.5) < 1e-6


def test_rerank_needs_embedding_and_stays_null_without_it(client, db_path, caplog):
    """没有 embedding 能力（conftest 默认 provider=none）时：
    enableRerank 是可选增强 —— 不报错、排序照旧、rerankScore 保持 null，记一条 WARN。"""
    insert_chunk(db_path, "seg-hr", content="员工每年享有五天年假。")

    with caplog.at_level("WARNING", logger="app.retrieval"):
        response = _retrieve(client, retrievalMode="bm25", enableRerank=True)

    assert response.status_code == 200, response.text
    segment = response.json()["segments"][0]
    assert segment["segmentId"] == "seg-hr"
    assert segment["rerankScore"] is None, "没能力精排时必须是 null，不是 0"
    assert "rerankScore 将为 null" in caplog.text


def test_rerank_puts_vectorless_chunks_at_the_tail(client, db_path, monkeypatch):
    """无向量的候选（embedding 未配置时期建的历史切片）：
    精排时拿不到余弦、垫到最后，而不是被整个丢掉 —— bm25 明明命中了它。"""
    insert_chunk(db_path, "seg-old", content="年假有几天，怎么请假？", vector=None)
    insert_chunk(db_path, "seg-new", content="带薪休假天数", vector=[0.9, 0.43589, 0.0])
    _patch_vector_provider(monkeypatch, query_vector=[1.0, 0.0, 0.0])

    body = _retrieve(client, enableRerank=True, topK=10).json()
    segments = body["segments"]
    order = [s["segmentId"] for s in segments]
    assert order == ["seg-new", "seg-old"]
    assert segments[1]["rerankScore"] is None
    assert segments[1]["bm25Score"] is not None, "它的 bm25 命中证据仍在（垫底不是消失）"