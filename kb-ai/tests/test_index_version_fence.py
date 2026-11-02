"""版本水位必须由 SQLite 原子保护，不能只依赖 Java 忽略旧回调。"""

from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
import threading

import pytest

from app.config import get_settings
from app.ingest import service
from app.store import bm25, db


@pytest.fixture
def store(tmp_path):
    path = tmp_path / "index.sqlite3"
    db.init_schema(path)
    return path


def chunks(version):
    return [{"segment_id": f"doc-{version}-0", "kb_id": "kb", "dept_id": "dept",
             "chunk_index": 0, "content": f"content-{version}"}]


def test_late_old_version_cannot_replace_newer_chunks(store):
    db.replace_document(store, "doc", 2, chunks(2))
    with pytest.raises(ValueError, match="stale index version"):
        db.replace_document(store, "doc", 1, chunks(1))
    rows = db.visible_rows(store, ["dept"], ["kb"])
    assert [(row["index_version"], row["content"]) for row in rows] == [(2, "content-2")]


@pytest.mark.parametrize("clear", ["empty_replace", "purge"])
def test_version_watermark_survives_empty_chunks_and_purge(store, clear):
    db.replace_document(store, "doc", 3, chunks(3))
    if clear == "purge":
        db.purge_kb(store, "kb", ["doc"])
    else:
        assert db.replace_document(store, "doc", 4, []) == 0
    db.init_schema(store)  # 重启初始化不能因为切片已空而丢掉水位。
    with pytest.raises(ValueError, match="stale index version"):
        db.replace_document(store, "doc", 2, chunks(2))
    assert db.count_document(store, "doc") == 0


@pytest.mark.parametrize("round_number", range(10))
def test_two_workers_cannot_check_then_overwrite_newer_version(store, round_number):
    barrier = threading.Barrier(2)

    def write(version):
        barrier.wait(timeout=5)
        try:
            return db.replace_document(store, "doc", version, chunks(version))
        except ValueError:
            return "stale"

    with ThreadPoolExecutor(max_workers=2) as pool:
        futures = [pool.submit(write, version) for version in (1, 2)]
        outcomes = [future.result(timeout=15) for future in futures]
    assert outcomes[1] == 1
    assert outcomes[0] in (1, "stale")
    assert db.get_chunk(store, "doc-2-0")["index_version"] == 2
    assert db.get_chunk(store, "doc-1-0") is None


def test_rejected_ingest_reports_failed_without_count_or_cache_eviction(store, tmp_path, monkeypatch):
    db.replace_document(store, "doc", 2, chunks(2))
    source = tmp_path / "document.txt"
    source.write_text("stale document content", encoding="utf-8")
    payloads, evictions = [], []
    monkeypatch.setattr(service, "notify_java", lambda settings, url, payload, trace: payloads.append(payload) or True)
    monkeypatch.setattr(service.bm25, "invalidate", lambda ids: evictions.extend(ids))
    settings = replace(get_settings(), data_dir=tmp_path)
    # Settings.db_path uses this name; keep the test on its isolated SQLite file.
    db.init_schema(settings.db_path)
    db.replace_document(settings.db_path, "doc", 2, chunks(2))
    service.process({"docId": "doc", "indexVersion": 1, "kbId": "kb", "deptId": "dept",
                     "fileUrl": str(source), "fileType": "txt", "callbackUrl": "/ignored"}, settings, None)
    assert payloads[0]["status"] == "FAILED"
    assert payloads[0]["indexVersion"] == 1
    assert "chunkCount" not in payloads[0]
    assert evictions == []


def test_failed_write_rolls_back_chunks_and_watermark(store):
    db.replace_document(store, "doc", 2, chunks(2))
    broken = chunks(3)
    del broken[0]["content"]
    with pytest.raises(KeyError):
        db.replace_document(store, "doc", 3, broken)
    assert db.get_chunk(store, "doc-2-0") is not None
    assert db.replace_document(store, "doc", 2, chunks(2)) == 1


def test_schema_migration_seeds_existing_version_and_is_idempotent(store):
    # Simulate a pre-fence database whose chunks have already reached V7.
    db.replace_document(store, "doc", 7, chunks(7))
    with db.connect(store) as conn:
        conn.execute("DROP TABLE IF EXISTS document_index")
    db.init_schema(store)
    db.init_schema(store)
    with pytest.raises(ValueError, match="stale index version"):
        db.replace_document(store, "doc", 6, chunks(6))


def test_old_read_snapshot_cannot_poison_same_version_cache_after_commit(store, monkeypatch):
    monkeypatch.setattr(bm25, "tokenize", lambda text: text.split())
    cache = bm25._TokenCache(10)
    db.replace_document(store, "doc", 2, chunks(2))
    old_snapshot = db.get_chunk(store, "doc-2-0")
    new_chunks = chunks(2)
    new_chunks[0]["content"] = "updated content"
    db.replace_document(store, "doc", 2, new_chunks)
    cache.invalidate("doc-2-0")
    # A retrieval that read before the commit finishes tokenizing after invalidation.
    cache.get_or_compute("doc-2-0", old_snapshot["content"])
    fresh = db.get_chunk(store, "doc-2-0")
    assert cache.get_or_compute("doc-2-0", fresh["content"]) == ["updated", "content"]
