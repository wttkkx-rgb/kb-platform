"""SQLite 持久任务与处理租约，任务受理和结果确认均在事务提交后返回。"""
from __future__ import annotations

import json
import sqlite3
import time
import uuid
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path

from ..store import db

MAX_ATTEMPTS = 3
_SCHEMA = """
CREATE TABLE IF NOT EXISTS ingest_job (
    task_id TEXT PRIMARY KEY,
    doc_id TEXT NOT NULL,
    index_version INTEGER NOT NULL,
    kb_id TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    trace_id TEXT,
    state TEXT NOT NULL CHECK(state IN ('PENDING','RUNNING','CALLBACK','DONE','CANCELLED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    callback_attempts INTEGER NOT NULL DEFAULT 0,
    available_at REAL NOT NULL,
    lease_until REAL,
    owner TEXT,
    result_json TEXT,
    last_error TEXT,
    created_at REAL NOT NULL,
    updated_at REAL NOT NULL,
    UNIQUE(doc_id, index_version)
);
CREATE INDEX IF NOT EXISTS idx_ingest_job_available ON ingest_job(state, available_at);
"""


class ConflictingJob(ValueError):
    """同一文档版本不能被不同内容或已取消的请求覆盖。"""


class LeaseLost(RuntimeError):
    """处理权已失效，当前任务不能继续提交索引或回调结果。"""


@dataclass(frozen=True)
class Job:
    task_id: str
    state: str
    attempts: int
    callback_attempts: int
    trace_id: str | None
    owner: str | None = field(repr=False)
    payload: dict = field(repr=False)
    result: dict | None = field(repr=False)


@contextmanager
def _connect(path: Path):
    with db.connect(path) as conn:
        # 受理成功代表任务已提交到磁盘，独立于进程内后台通知。
        conn.execute("PRAGMA synchronous=FULL")
        yield conn


def init_schema(path: Path) -> None:
    with _connect(path) as conn:
        conn.executescript(_SCHEMA)


def new_task_id() -> str:
    return uuid.uuid4().hex[:16]


def _job(row: sqlite3.Row | None) -> Job | None:
    if row is None:
        return None
    return Job(
        task_id=row["task_id"], state=row["state"], attempts=row["attempts"],
        callback_attempts=row["callback_attempts"], trace_id=row["trace_id"], owner=row["owner"],
        payload=json.loads(row["payload_json"]),
        result=json.loads(row["result_json"]) if row["result_json"] else None,
    )


def get_job(path: Path, task_id: str) -> Job | None:
    with _connect(path) as conn:
        return _job(conn.execute("SELECT * FROM ingest_job WHERE task_id=?", (task_id,)).fetchone())


def enqueue(path: Path, payload: dict, trace_id: str | None) -> str:
    values = dict(payload)
    values.pop("traceId", None)
    encoded = json.dumps(values, ensure_ascii=False, sort_keys=True)
    now = time.time()
    with _connect(path) as conn:
        conn.execute("BEGIN IMMEDIATE")
        existing = conn.execute("SELECT task_id,payload_json,state FROM ingest_job WHERE doc_id=? AND index_version=?",
                                (values["docId"], values["indexVersion"])).fetchone()
        if existing is not None:
            original = json.loads(existing["payload_json"])
            same_scope = original["kbId"] == values["kbId"] and original["deptId"] == values["deptId"]
            if not same_scope or existing["state"] == "CANCELLED":
                raise ConflictingJob("同一文档版本已受理其他内容或已取消，请使用新的索引版本")
            # 首次受理的处理参数保持固定，重投只重发结果，避免响应丢失触发重复向量化。
            if existing["state"] == "DONE":
                conn.execute("UPDATE ingest_job SET state='CALLBACK',available_at=?,updated_at=? WHERE task_id=?",
                             (now, now, existing["task_id"]))
            return existing["task_id"]
        task_id = new_task_id()
        conn.execute("""INSERT INTO ingest_job
            (task_id,doc_id,index_version,kb_id,payload_json,trace_id,state,available_at,created_at,updated_at)
            VALUES (?,?,?,?,?,?,'PENDING',?,?,?)""",
            (task_id, values["docId"], values["indexVersion"], values["kbId"], encoded, trace_id, now, now, now))
    return task_id


def claim(path: Path, task_id: str | None = None, *, lease_seconds: float = 60, now: float | None = None) -> Job | None:
    now = time.time() if now is None else now
    with _connect(path) as conn:
        conn.execute("BEGIN IMMEDIATE")
        # 小规模部署每个任务库串行处理，多个进程也共用这一处理上限。
        active = conn.execute("SELECT 1 FROM ingest_job WHERE owner IS NOT NULL AND lease_until>? "
                              "AND state IN ('RUNNING','CALLBACK') LIMIT 1", (now,)).fetchone()
        if active:
            return None
        row = conn.execute("""SELECT * FROM ingest_job
            WHERE state IN ('PENDING','RUNNING','CALLBACK') AND available_at<=?
              AND (owner IS NULL OR lease_until<=?) AND (? IS NULL OR task_id=?)
            ORDER BY created_at,task_id LIMIT 1""", (now, now, task_id, task_id)).fetchone()
        if row is None:
            return None
        state = "CALLBACK" if row["state"] == "CALLBACK" else "RUNNING"
        attempts = row["attempts"]
        if state == "RUNNING":
            attempts += 1
        conn.execute("UPDATE ingest_job SET state=?,attempts=?,owner=?,lease_until=?,updated_at=? WHERE task_id=?",
                     (state, attempts, uuid.uuid4().hex, now + lease_seconds, now, row["task_id"]))
        return _job(conn.execute("SELECT * FROM ingest_job WHERE task_id=?", (row["task_id"],)).fetchone())


def require_lease(conn: sqlite3.Connection, job: Job) -> None:
    row = conn.execute("SELECT 1 FROM ingest_job WHERE task_id=? AND owner=? AND lease_until>? AND state=?",
                       (job.task_id, job.owner, time.time(), job.state)).fetchone()
    if row is None:
        raise LeaseLost(job.task_id)


def renew(path: Path, job: Job, lease_seconds: float) -> bool:
    now = time.time()
    with _connect(path) as conn:
        return conn.execute("UPDATE ingest_job SET lease_until=?,updated_at=? WHERE task_id=? AND owner=? "
                            "AND lease_until>? AND state IN ('RUNNING','CALLBACK')",
                            (now + lease_seconds, now, job.task_id, job.owner, now)).rowcount == 1


def save_result(path: Path, job: Job, result: dict, retryable: bool) -> None:
    now = time.time()
    with _connect(path) as conn:
        conn.execute("BEGIN IMMEDIATE")
        require_lease(conn, job)
        if result["status"] == "FAILED" and retryable and job.attempts < MAX_ATTEMPTS:
            conn.execute("UPDATE ingest_job SET state='PENDING',owner=NULL,lease_until=NULL,available_at=?,"
                         "last_error=?,updated_at=? WHERE task_id=?",
                         (now + 2 ** job.attempts, result.get("errorMessage"), now, job.task_id))
        else:
            conn.execute("UPDATE ingest_job SET state='CALLBACK',result_json=?,last_error=NULL,updated_at=? WHERE task_id=?",
                         (json.dumps(result, ensure_ascii=False), now, job.task_id))


def acknowledge(path: Path, job: Job, delivered: bool) -> None:
    now = time.time()
    with _connect(path) as conn:
        conn.execute("BEGIN IMMEDIATE")
        require_lease(conn, job)
        attempts = job.callback_attempts + 1
        state = "DONE" if delivered else "CALLBACK"
        delay = min(2 ** min(attempts, 6), 60)
        conn.execute("UPDATE ingest_job SET state=?,owner=NULL,lease_until=NULL,callback_attempts=?,"
                     "available_at=?,last_error=?,updated_at=? WHERE task_id=?",
                     (state, attempts, now + delay, None if delivered else "callback_unavailable", now, job.task_id))


def cancel(path: Path, kb_id: str, doc_ids: list[str] | None) -> int:
    if doc_ids == []:
        return 0
    where, params = "kb_id=?", [kb_id]
    if doc_ids is not None:
        cleaned = list(dict.fromkeys(value.strip() for value in doc_ids if value.strip()))
        if not cleaned:
            return 0
        where += " AND doc_id IN (" + ",".join("?" for _ in cleaned) + ")"
        params.extend(cleaned)
    with _connect(path) as conn:
        return conn.execute("UPDATE ingest_job SET state='CANCELLED',owner=NULL,lease_until=NULL,updated_at=? "
                            "WHERE " + where + " AND state IN ('PENDING','RUNNING','CALLBACK')",
                            [time.time(), *params]).rowcount


def summary(path: Path) -> dict[str, int]:
    with _connect(path) as conn:
        return {row["state"]: row["total"] for row in conn.execute(
            "SELECT state,COUNT(*) AS total FROM ingest_job GROUP BY state")}
