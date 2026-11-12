"""持久任务、失效租约和待回调结果的回归，使用临时 SQLite 与本地夹具。"""
import json
import time
from dataclasses import replace

import pytest
from fastapi import BackgroundTasks
from fastapi.testclient import TestClient

from app.config import INTERNAL_TOKEN_HEADER, get_settings
from app.store import db


def payload(doc_id="durable-doc", version=1):
    return {
        "docId": doc_id, "kbId": "job-kb", "deptId": "1001", "docTitle": "示例制度",
        "fileUrl": "file:///not-read-in-unit-test.md", "fileType": "md",
        "chunkSize": 200, "chunkOverlap": 0, "indexVersion": version,
        "callbackUrl": "/internal/ai/callback/ingest",
    }


def test_accepted_ingest_is_on_disk_before_background_execution(tmp_path, monkeypatch):
    from app.main import create_app

    # 模拟响应返回后进程立即退出，后台处理完全没有机会执行。
    monkeypatch.setattr(BackgroundTasks, "add_task", lambda *args, **kwargs: None)
    with TestClient(create_app()) as client:
        # 暂停恢复轮询，确保这里只验证受理事务。
        runner = getattr(client.app.state, "ingest_worker", None)
        if runner is not None:
            runner.stop()
        response = client.post("/ai/ingest", json=payload(), headers={
            INTERNAL_TOKEN_HEADER: get_settings().internal_token,
        })
    assert response.status_code == 200
    with db.connect(get_settings().db_path) as conn:
        tables = {row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        assert "ingest_job" in tables, "accepted=true 之前应将任务持久化"
        stored = conn.execute("SELECT * FROM ingest_job WHERE task_id=?", (response.json()["taskId"],)).fetchone()
    assert stored is not None
    assert stored["state"] == "PENDING"
    assert json.loads(stored["payload_json"])["docId"] == "durable-doc"


@pytest.fixture
def queue_settings(tmp_path):
    from app.ingest import jobs
    settings = replace(get_settings(), data_dir=tmp_path / "queue")
    db.init_schema(settings.db_path)
    jobs.init_schema(settings.db_path)
    return settings


def test_duplicate_delivery_reuses_one_task_and_detects_conflicting_payload(queue_settings):
    from app.ingest import jobs
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace-1")
    assert jobs.enqueue(path, {**payload(), "traceId": "different"}, "trace-2") == task_id
    with pytest.raises(jobs.ConflictingJob):
        jobs.enqueue(path, {**payload(), "kbId": "another-kb"}, "trace-3")
    with db.connect(path) as conn:
        assert conn.execute("SELECT COUNT(*) FROM ingest_job").fetchone()[0] == 1


def test_claim_is_exclusive_and_expired_owner_cannot_write(queue_settings):
    from app.ingest import jobs
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace")
    first = jobs.claim(path, task_id, lease_seconds=30)
    assert first is not None
    assert jobs.claim(path, task_id) is None
    second = jobs.claim(path, task_id, now=time.time() + 31)
    assert second is not None and second.owner != first.owner
    assert second.attempts == 2
    with db.connect(path) as conn:
        with pytest.raises(jobs.LeaseLost):
            jobs.require_lease(conn, first)


def test_old_owner_cannot_commit_index_after_task_takeover(queue_settings):
    from app.ingest import jobs
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace")
    first = jobs.claim(path, task_id, lease_seconds=30)
    jobs.claim(path, task_id, now=time.time() + 31)
    with pytest.raises(jobs.LeaseLost):
        db.replace_document(path, "durable-doc", 1, [], write_guard=lambda conn: jobs.require_lease(conn, first))
    with db.connect(path) as conn:
        assert conn.execute("SELECT COUNT(*) FROM document_index WHERE doc_id='durable-doc'").fetchone()[0] == 0


def test_callback_retry_uses_persisted_result_without_reindex(queue_settings, monkeypatch):
    from app.ingest import jobs, service, worker
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace")
    processed, callbacks = [], []

    def process(req, settings, trace_id, *, result_sink, write_guard):
        processed.append(req["docId"])
        result_sink({"docId": req["docId"], "indexVersion": 1, "status": "READY", "chunkCount": 2}, False)

    def notify(*args, **kwargs):
        callbacks.append(args[2])
        return len(callbacks) > 1

    monkeypatch.setattr(service, "process", process)
    monkeypatch.setattr(service, "notify_java", notify)
    worker.run_job(queue_settings, task_id)
    pending = jobs.get_job(path, task_id)
    assert pending.state == "CALLBACK"
    assert pending.result["chunkCount"] == 2
    with db.connect(path) as conn:
        conn.execute("UPDATE ingest_job SET available_at=0 WHERE task_id=?", (task_id,))
    worker.run_job(queue_settings, task_id)
    assert jobs.get_job(path, task_id).state == "DONE"
    assert processed == ["durable-doc"]
    assert callbacks == [pending.result, pending.result]


def test_processing_retry_is_bounded_and_failure_is_reported(queue_settings, monkeypatch):
    from app.ingest import jobs, service, worker
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace")
    attempts, callbacks = [], []

    def fail(req, settings, trace_id, *, result_sink, write_guard):
        attempts.append(req["docId"])
        raise RuntimeError("transient test failure")

    def notify(*args, **kwargs):
        callbacks.append(args[2])
        return True

    monkeypatch.setattr(service, "process", fail)
    monkeypatch.setattr(service, "notify_java", notify)
    for _ in range(3):
        worker.run_job(queue_settings, task_id)
        with db.connect(path) as conn:
            conn.execute("UPDATE ingest_job SET available_at=0 WHERE task_id=?", (task_id,))
    assert jobs.get_job(path, task_id).state == "DONE"
    assert len(attempts) == 3
    assert len(callbacks) == 1
    assert callbacks[0]["status"] == "FAILED" and callbacks[0]["errorMessage"]


def test_purge_cancels_pending_and_running_tasks(queue_settings):
    from app.ingest import jobs
    path = queue_settings.db_path
    first = jobs.enqueue(path, payload(), "trace")
    second = jobs.enqueue(path, payload("other-doc"), "trace")
    owner = jobs.claim(path, first)
    assert jobs.cancel(path, "job-kb", ["durable-doc"]) == 1
    assert jobs.get_job(path, first).state == "CANCELLED"
    assert jobs.get_job(path, second).state == "PENDING"
    with db.connect(path) as conn:
        with pytest.raises(jobs.LeaseLost):
            jobs.require_lease(conn, owner)
    assert jobs.cancel(path, "job-kb", []) == 0
    assert jobs.cancel(path, "job-kb", None) == 1


def test_zero_overlap_is_preserved_and_result_can_be_persisted(queue_settings, tmp_path):
    from app.ingest import service
    file = tmp_path / "document.md"
    file.write_text("# 测试\n\n零重叠也应可以解析。", encoding="utf-8")
    results = []
    service.process({**payload(), "fileUrl": file.as_uri(), "chunkSize": 20}, queue_settings, "trace",
        result_sink=lambda result, retryable: results.append((result, retryable)), write_guard=None)
    assert results[0][0]["status"] == "READY"
    assert results[0][0]["chunkCount"] > 0
    assert results[0][1] is False


def test_concurrent_workers_claim_only_one_task(queue_settings):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Barrier
    from app.ingest import jobs
    path = queue_settings.db_path
    jobs.enqueue(path, payload("first"), "trace")
    jobs.enqueue(path, payload("second"), "trace")
    barrier = Barrier(2)

    def claim():
        barrier.wait(timeout=3)
        return jobs.claim(path)

    with ThreadPoolExecutor(max_workers=2) as pool:
        results = [future.result(timeout=5) for future in [pool.submit(claim), pool.submit(claim)]]
    assert sum(job is not None for job in results) == 1


def test_persisted_terminal_result_cannot_be_overwritten(queue_settings):
    from app.ingest import jobs
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace")
    owner = jobs.claim(path, task_id)
    ready = {"docId": "durable-doc", "indexVersion": 1, "status": "READY", "chunkCount": 1}
    jobs.save_result(path, owner, ready, False)
    with pytest.raises(jobs.LeaseLost):
        jobs.save_result(path, owner, {"status": "FAILED", "errorMessage": "late failure"}, True)
    assert jobs.get_job(path, task_id).result == ready


def test_expired_running_task_is_recovered_by_new_worker(queue_settings, monkeypatch):
    from app.ingest import jobs, service, worker
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace")
    owner = jobs.claim(path, task_id)
    with db.connect(path) as conn:
        conn.execute("UPDATE ingest_job SET lease_until=0 WHERE task_id=?", (task_id,))
    callbacks = []

    def process(req, settings, trace_id, *, result_sink, write_guard):
        result_sink({"docId": req["docId"], "indexVersion": 1, "status": "READY", "chunkCount": 1}, False)

    def notify(*args, **kwargs):
        callbacks.append(args[2])
        return True

    monkeypatch.setattr(service, "process", process)
    monkeypatch.setattr(service, "notify_java", notify)
    worker.run_job(queue_settings, task_id)
    recovered = jobs.get_job(path, task_id)
    assert recovered.state == "DONE" and recovered.attempts == 2
    assert len(callbacks) == 1
    with db.connect(path) as conn:
        with pytest.raises(jobs.LeaseLost):
            jobs.require_lease(conn, owner)


def test_lifespan_recovers_previously_queued_task(monkeypatch):
    from threading import Event
    from app.ingest import jobs, service
    from app.main import create_app

    app = create_app()
    path = get_settings().db_path
    task_id = jobs.enqueue(path, payload("restart-doc"), "restart-trace")
    called = Event()

    def process(req, settings, trace_id, *, result_sink, write_guard):
        result_sink({"docId": req["docId"], "indexVersion": 1, "status": "READY", "chunkCount": 1}, False)

    def notify(*args, **kwargs):
        called.set()
        return True

    monkeypatch.setattr(service, "process", process)
    monkeypatch.setattr(service, "notify_java", notify)
    with TestClient(app):
        assert called.wait(timeout=3), "启动时应扫描并恢复已持久化的任务"
    assert jobs.get_job(path, task_id).state == "DONE"


def test_callback_requires_explicit_valid_acknowledgement(queue_settings, monkeypatch):
    import httpx
    from app.ingest import service
    response = httpx.Response(200, text="upstream maintenance page")
    monkeypatch.setattr(service.httpx, "post", lambda *args, **kwargs: response)
    assert service.notify_java(queue_settings, "/callback", {"docId": "doc"}, None) is False
    response = httpx.Response(200, json={"code": 0, "data": {}})
    assert service.notify_java(queue_settings, "/callback", {"docId": "doc"}, None) is False


def test_non_retryable_parse_error_reports_failure_once(queue_settings, monkeypatch):
    from app.errors import ApiError
    from app.ingest import jobs, service, worker
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace")
    callbacks = []

    def parse(*args, **kwargs):
        raise ApiError(422, "document_unreadable", "文档内容不可读取")

    def notify(*args, **kwargs):
        callbacks.append(args[2])
        return True

    monkeypatch.setattr(service, "parse_document", parse)
    monkeypatch.setattr(service, "notify_java", notify)
    worker.run_job(queue_settings, task_id)
    assert jobs.get_job(path, task_id).state == "DONE"
    assert jobs.get_job(path, task_id).attempts == 1
    assert callbacks[0]["status"] == "FAILED"


def test_completed_redelivery_resends_result_without_changing_first_payload(queue_settings, monkeypatch):
    from app.ingest import jobs, service, worker
    path = queue_settings.db_path
    task_id = jobs.enqueue(path, payload(), "trace")
    owner = jobs.claim(path, task_id)
    ready = {"docId": "durable-doc", "indexVersion": 1, "status": "READY", "chunkCount": 2}
    jobs.save_result(path, owner, ready, False)
    jobs.acknowledge(path, jobs.get_job(path, task_id), True)
    assert jobs.enqueue(path, {**payload(), "docTitle": "后来修改的标题", "aclDeptIds": ["1000"]}, "retry") == task_id
    callbacks = []

    def forbidden(*args, **kwargs):
        pytest.fail("已完成的任务不应重新解析或向量化")

    def notify(*args, **kwargs):
        callbacks.append(args[2])
        return True

    monkeypatch.setattr(service, "process", forbidden)
    monkeypatch.setattr(service, "notify_java", notify)
    worker.run_job(queue_settings, task_id)
    assert callbacks == [ready]
    assert jobs.get_job(path, task_id).payload["docTitle"] == "示例制度"
    assert jobs.get_job(path, task_id).state == "DONE"


def test_callback_concurrent_update_is_retried(queue_settings, monkeypatch):
    import httpx
    from app.ingest import service
    response = httpx.Response(200, json={"code": 0, "data": {
        "accepted": True, "applied": False, "reason": "CONCURRENT_UPDATE",
    }})
    monkeypatch.setattr(service.httpx, "post", lambda *args, **kwargs: response)
    assert service.notify_java(queue_settings, "/callback", {"docId": "doc"}, None) is False
