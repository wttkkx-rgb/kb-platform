"""解析任务的恢复轮询，后台通知和重启扫描共用同一套租约处理逻辑。"""
from __future__ import annotations

import logging
import threading

from ..config import Settings
from . import jobs, service

logger = logging.getLogger(__name__)
POLL_SECONDS = 1.0


def _heartbeat(settings: Settings, job: jobs.Job, stopped: threading.Event) -> None:
    while not stopped.wait(settings.ingest_lease_seconds / 3):
        try:
            if not jobs.renew(settings.db_path, job, settings.ingest_lease_seconds):
                return
        except Exception:
            logger.exception("解析任务租约续期失败 taskId=%s", job.task_id)


def _failure(job: jobs.Job, message: str) -> dict:
    return {"docId": job.payload["docId"], "indexVersion": job.payload["indexVersion"],
            "status": "FAILED", "errorMessage": message}


def run_job(settings: Settings, task_id: str | None = None) -> None:
    job = jobs.claim(settings.db_path, task_id, lease_seconds=settings.ingest_lease_seconds)
    if job is None:
        return
    stopped = threading.Event()
    heartbeat = threading.Thread(target=_heartbeat, args=(settings, job, stopped), daemon=True)
    heartbeat.start()
    try:
        if job.state == "RUNNING":
            def persist_result(result: dict, retryable: bool) -> None:
                jobs.save_result(settings.db_path, job, result, retryable)

            if job.attempts > jobs.MAX_ATTEMPTS:
                persist_result(_failure(job, "解析任务多次中断，请重新发起文档处理"), False)
            else:
                try:
                    service.process(job.payload, settings, job.trace_id, result_sink=persist_result,
                                    write_guard=lambda conn: jobs.require_lease(conn, job))
                except jobs.LeaseLost:
                    raise
                except Exception as exc:
                    logger.exception("解析任务处理异常 taskId=%s", job.task_id)
                    persist_result(_failure(job, "内部处理异常：" + type(exc).__name__), True)
        current = jobs.get_job(settings.db_path, job.task_id)
        if current is not None and current.state == "CALLBACK" and current.owner == job.owner:
            delivered = service.notify_java(settings, current.payload["callbackUrl"], current.result,
                                            current.trace_id, allow_missing_document=True)
            jobs.acknowledge(settings.db_path, current, delivered)
    except jobs.LeaseLost:
        logger.info("解析任务已被取消或接管 taskId=%s", job.task_id)
    finally:
        stopped.set()
        heartbeat.join(timeout=1)


class IngestWorker:
    def __init__(self, settings: Settings):
        self.settings = settings
        self._stopped = threading.Event()
        self._thread = threading.Thread(target=self._run, name="ingest-recovery", daemon=True)

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stopped.set()
        self._thread.join(timeout=2)

    def _run(self) -> None:
        while not self._stopped.is_set():
            try:
                run_job(self.settings)
            except Exception:
                logger.exception("持久解析任务轮询失败，将在下一轮继续")
            self._stopped.wait(POLL_SECONDS)
