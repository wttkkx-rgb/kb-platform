"""向量存储（`app/store/vector.py`）与 `chunk.vector` 列的落地。

【最值钱的是哪几条】
- `test_rank_drops_scores_below_or_equal_zero`：钉住 `sim > 0` 才算命中这条口径 ——
  它是向量通道的 `hit` 判据，和 bm25 的"score > 0"是同一套语义。
- `test_rank_skips_rows_without_vector`：embedding 未配置时期建的切片（vector=NULL）
  不该进向量通道，否则半成品数据会静默污染检索。
- `test_existing_table_gets_vector_column`：老库的 chunk 表没有 vector 列，
  `init_schema` 要补上 —— 这条模拟"升级前建的库"。
"""

from __future__ import annotations

import struct

import pytest

from app.store import db, vector
from tests.conftest import insert_chunk


def test_pack_unpack_roundtrip():
    original = [0.1, -0.2, 0.3, 0.0, 1.5]
    blob = vector.pack(original)
    restored = vector.unpack(blob)
    assert restored == pytest.approx(original, abs=1e-6)


def test_pack_is_float32_little_endian():
    blob = vector.pack([1.0, 2.5])
    assert len(blob) == 8  # 2 个 float32
    assert struct.unpack("<2f", blob) == (1.0, 2.5)


def test_pack_empty_raises():
    with pytest.raises(ValueError):
        vector.pack([])


def test_cosine():
    assert vector.cosine([1.0, 0.0], [1.0, 0.0]) == pytest.approx(1.0)
    assert vector.cosine([1.0, 0.0], [0.0, 1.0]) == pytest.approx(0.0)
    assert vector.cosine([1.0, 0.0], [0.0, 0.0]) == 0.0
    assert vector.cosine([0.0, 0.0], [1.0, 0.0]) == 0.0
    with pytest.raises(ValueError):
        vector.cosine([1.0], [1.0, 2.0])


def _row(segment_id, blob):
    # 造与 db.visible_rows 一致的 sqlite3.Row 形态（rank 只读下标，用 dict 亦可）
    return {"segment_id": segment_id, "vector": blob}


def test_rank_orders_by_cosine_descending():
    query = [1.0, 0.0, 0.0]
    rows = [
        _row("c", vector.pack([0.6, 0.8, 0.0])),   # cos 0.6
        _row("a", vector.pack([1.0, 0.0, 0.0])),   # cos 1.0
        _row("b", vector.pack([0.8, 0.6, 0.0])),   # cos 0.8
    ]
    ranked = vector.rank(rows, query, 10)
    assert [sid for sid, _ in ranked] == ["a", "b", "c"]


def test_rank_drops_scores_below_or_equal_zero():
    query = [1.0, 0.0, 0.0]
    rows = [
        _row("pos", vector.pack([1.0, 0.0, 0.0])),  # cos 1.0
        _row("orth", vector.pack([0.0, 1.0, 0.0])),  # cos 0 — 不算命中
        _row("neg", vector.pack([-1.0, 0.0, 0.0])),  # cos -1 — 不算命中
    ]
    ranked = vector.rank(rows, query, 10)
    assert [sid for sid, _ in ranked] == ["pos"]


def test_rank_skips_rows_without_vector():
    query = [1.0, 0.0]
    rows = [
        _row("no-vec", None),                       # 未配置时期建的切片
        _row("has-vec", vector.pack([1.0, 0.0])),
    ]
    ranked = vector.rank(rows, query, 10)
    assert [sid for sid, _ in ranked] == ["has-vec"]


def test_rank_respects_top_k():
    query = [1.0, 0.0]
    rows = [
        _row("a", vector.pack([1.0, 0.0])),
        _row("b", vector.pack([0.9, 0.1])),
        _row("c", vector.pack([0.8, 0.2])),
    ]
    assert [sid for sid, _ in vector.rank(rows, query, 2)] == ["a", "b"]


# ============================================================ 与 db 层的关系

def test_replace_document_stores_and_reads_vector(db_path):
    insert_chunk(db_path, "seg-v", content="有向量", vector=[1.0, 0.0, 0.0])
    rows = db.visible_rows(db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert rows[0]["vector"] is not None
    assert vector.unpack(rows[0]["vector"]) == pytest.approx([1.0, 0.0, 0.0], abs=1e-6)


def test_replace_document_absent_vector_is_null(db_path):
    insert_chunk(db_path, "seg-no", content="没向量")
    rows = db.visible_rows(db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert rows[0]["vector"] is None


def test_existing_table_gets_vector_column(tmp_path, db_path):
    """★ 老库升级：chunk 表先建成（无 vector 列），init_schema 要补上而不破坏数据。"""
    import sqlite3

    legacy_path = tmp_path / "legacy.sqlite3"
    conn = sqlite3.connect(legacy_path)
    conn.executescript(
        """
        CREATE TABLE chunk (
            segment_id TEXT PRIMARY KEY, doc_id TEXT NOT NULL, kb_id TEXT NOT NULL,
            doc_title TEXT, heading_path TEXT, page_no INTEGER, dept_id TEXT NOT NULL,
            acl_dept_ids TEXT NOT NULL DEFAULT '[]', chunk_index INTEGER NOT NULL,
            index_version INTEGER NOT NULL, ocr INTEGER NOT NULL DEFAULT 0,
            content TEXT NOT NULL, char_count INTEGER NOT NULL, created_at TEXT NOT NULL
        );
        INSERT INTO chunk (segment_id, doc_id, kb_id, dept_id, acl_dept_ids, chunk_index,
                           index_version, ocr, content, char_count, created_at)
        VALUES ('old-1-0', 'old', '5001', '1001', '[]', 0, 1, 0, '旧数据', 3, '2026-01-01 00:00:00');
        """
    )
    conn.commit()
    conn.close()

    db.init_schema(legacy_path)

    conn = sqlite3.connect(legacy_path)
    conn.row_factory = sqlite3.Row
    columns = {row["name"] for row in conn.execute("PRAGMA table_info(chunk)")}
    assert "vector" in columns, "init_schema 没给老表补 vector 列"
    row = conn.execute("SELECT content, vector FROM chunk WHERE segment_id = 'old-1-0'").fetchone()
    assert row["content"] == "旧数据", "迁移不该碰已有数据"
    assert row["vector"] is None, "老数据的 vector 应为 NULL（未配置时期建的）"
    conn.close()