"""ingest 全流程 + 回调 Java `#36`。

【为什么这里起一个真的 HTTP 桩服务，而不是 monkeypatch 掉 `httpx.post`】
回调这一段的风险全在"线"上：请求头叫什么、token 放在哪、字段名拼不拼得上、
对面 401 时该不该重发。把 `httpx.post` 换成假的，这些全都被绕过了 ——
测的只剩自己的代码调用了自己的代码。

【两种响应的处置为什么不一样】
判据是既有的那条铁律：**重发安不安全**。
  - `200 + accepted=true` → 受理了，发 1 次；
  - `200 + accepted=false` → 不受理（目前只有 DOC_NOT_FOUND），重试不会自愈，
    但状态没推回去，所以**要报出来**（这条曾经被我漏掉，见 `notify_java` 的注释）；
  - `401` → token 不匹配，配置错了不会自己好，发 1 次就停；
  - `500` → 对面那一刻在重启，值得再试，发 3 次。
"""

from __future__ import annotations

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from app.config import INTERNAL_TOKEN_HEADER, TRACE_ID_HEADER, Settings, get_settings
from app.ingest import service
from app.store import db

_ACCEPTED = {"code": 0, "message": "ok", "data": {"accepted": True, "applied": True, "reason": None}, "traceId": "x"}
_REJECTED = {
    "code": 0,
    "message": "ok",
    "data": {"accepted": False, "applied": False, "reason": "DOC_NOT_FOUND"},
    "traceId": "x",
}


class StubJava:
    """一个只做两件事的桩：记下收到的请求，按脚本回响应。"""

    def __init__(self, status: int = 200, body: dict | None = None, fail_first: int = 0) -> None:
        self.status = status
        self.body = body if body is not None else _ACCEPTED
        #: 前 N 次先回 5xx，用来验"重试后成功"（不是所有重试都注定失败）。
        self.fail_first = fail_first
        self.requests: list[dict] = []
        self._lock = threading.Lock()

    def record(self, item: dict) -> None:
        with self._lock:
            self.requests.append(item)

    def decide(self) -> tuple[int, dict]:
        with self._lock:
            if self.fail_first > 0:
                self.fail_first -= 1
                return 503, {"code": 50000, "message": "暂时不可用"}
            return self.status, self.body

    @property
    def payloads(self) -> list[dict]:
        return [item["payload"] for item in self.requests]


def _handler_factory(stub: StubJava):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_POST(self) -> None:  # noqa: N802 （http.server 的命名）
            length = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(length) if length else b""
            stub.record(
                {
                    "path": self.path,
                    "token": self.headers.get(INTERNAL_TOKEN_HEADER),
                    "trace": self.headers.get(TRACE_ID_HEADER),
                    "payload": json.loads(raw or b"{}"),
                }
            )
            status, body_obj = stub.decide()
            body = json.dumps(body_obj).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args) -> None:  # 静音，别把桩服务的日志混进测试输出
            pass

    return Handler


@pytest.fixture
def stub():
    stub_java = StubJava()
    server = ThreadingHTTPServer(("127.0.0.1", 0), _handler_factory(stub_java))
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    stub_java.base_url = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        yield stub_java
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


@pytest.fixture
def settings() -> Settings:
    return get_settings()


@pytest.fixture
def embedding_stub():
    """一个真 HTTP 的 OpenAI 兼容 `/v1/embeddings` 桩（见 tests/embedding_stub.py）。

    每个用例一个新桩（端口随机、状态干净）：它的行为（状态码 / 向量函数）是可变的。
    """
    from tests.embedding_stub import EmbeddingsStub

    _stub = EmbeddingsStub().start()
    try:
        yield _stub
    finally:
        _stub.stop()


def _ingest_payload(stub: StubJava, file_url: str, *, doc_id="9001", index_version=1, chunk_size=200) -> dict:
    """§4.1 的报文。字段名与 Java 的 `AiIngestReq` 逐字一致。"""
    return {
        "docId": doc_id,
        "kbId": "5001",
        "docTitle": "年假制度",
        "deptId": "1001",
        "aclDeptIds": ["1001"],
        "fileUrl": file_url,
        "fileType": "md",
        "chunkSize": chunk_size,
        "chunkOverlap": 20,
        "indexVersion": index_version,
        "callbackUrl": f"{stub.base_url}/internal/ai/callback/ingest",
    }


def _write_doc(tmp_path) -> object:
    doc = tmp_path / "年假制度.md"
    doc.write_text(
        "# 年假制度\n\n员工每年享有五天年假。工作满三年后增加到十天。\n\n离职时按已工作时间折算。",
        encoding="utf-8",
    )
    return doc


# ------------------------------------------------------------------ ingest 全流程


def test_ingest_writes_chunks_and_reports_readiness(tmp_path, stub, settings):
    """真文件进 → 切片落库 → 回调 READY 且带上真实 chunkCount。"""
    doc = _write_doc(tmp_path)
    service.process(_ingest_payload(stub, doc.as_uri()), settings, "trace-ingest-1")

    rows = db.visible_rows(settings.db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert rows, "切片一条都没落库"
    # segment_id 必须是确定性的 docId-版本-序号（待定项 ② 的答案候选）
    assert [row["segment_id"] for row in rows] == [f"9001-1-{n}" for n in range(len(rows))]
    assert all(row["doc_id"] == "9001" and row["dept_id"] == "1001" for row in rows)
    assert all(row["content"].strip() for row in rows), "有空切片"

    assert len(stub.requests) == 1, "正常情况只该回调一次"
    request = stub.requests[0]
    assert request["path"] == "/internal/ai/callback/ingest"
    assert request["token"] == settings.internal_token, "X-Internal-Token 没带上，Java 侧会被 401 挡掉"
    assert request["trace"] == "trace-ingest-1", "traceId 没透传到回调，两侧日志串不起来"

    payload = request["payload"]
    assert payload["status"] == "READY"
    assert payload["docId"] == "9001"
    assert payload["indexVersion"] == 1
    assert payload["chunkCount"] == len(rows)
    assert payload["errorMessage"] is None
    assert isinstance(payload["costMs"], int)


def test_ingest_accepts_a_plain_path_as_well_as_file_uri(tmp_path, stub, settings):
    """`fileUrl` 两种形态都要能用。

    `file:///F:/a.md` 在 Windows 上被 `urlparse` 解析成 `/F:/a.md`，
    前导斜杠不去掉的话 `Path` 会把它当成"当前盘根下名为 F: 的目录" → 报文件不存在，
    而那个路径看着很像对的。这条把两种形态都钉住。
    """
    doc = _write_doc(tmp_path)
    plain = _ingest_payload(stub, str(doc), doc_id="9002")
    service.process(plain, settings, None)

    rows = db.visible_rows(settings.db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert [row["segment_id"] for row in rows] == [f"9002-1-{n}" for n in range(len(rows))]
    assert stub.payloads[0]["status"] == "READY"


def test_ingest_failure_is_reported_with_reason_and_without_chunk_count(stub, settings):
    """文件取不到 → FAILED + errorMessage，且**不传 chunkCount**。

    "不传"与"传 0"语义不同（Java 侧是包装类型 Integer，"不传"= 这次没报数，
    不该把库里的值抹成 0），所以失败的报文里这个键必须**不存在**。
    """
    payload = _ingest_payload(stub, "F:/definitely/not/here.md", doc_id="9003")
    service.process(payload, settings, None)

    assert len(stub.requests) == 1
    reported = stub.payloads[0]
    assert reported["status"] == "FAILED"
    assert reported["errorMessage"], "FAILED 必须带原因（Java 侧会因此拒收整条回调）"
    assert "chunkCount" not in reported, "失败时不该带 chunkCount"


# ------------------------------------------------------------------ 回调的四种响应


def _notify(stub, settings, trace_id="trace-cb"):
    return service.notify_java(
        settings,
        f"{stub.base_url}/internal/ai/callback/ingest",
        {"docId": "9001", "status": "READY", "indexVersion": 1, "chunkCount": 3},
        trace_id,
    )


def test_duplicate_callback_response_is_not_retried(stub, settings):
    """`accepted=true, applied=false`（幂等被吞）→ 成功，**不重发**。

    这是 Java 侧幂等判据存在的意义：重发安全，但没必要 —— 受理了就不再试。
    """
    stub.body = {
        "code": 0,
        "message": "ok",
        "data": {"accepted": True, "applied": False, "reason": "DUPLICATE"},
        "traceId": "x",
    }
    assert _notify(stub, settings) is True
    assert len(stub.requests) == 1


def test_accepted_false_is_reported_as_failure_without_retry(stub, settings):
    """★ `accepted=false`（DOC_NOT_FOUND）必须被当成失败报出来，且不重试。

    漏看 `accepted` 的后果：一条 ERROR 级的故障（文档状态永远推不回去、界面一直转圈）
    被记成 INFO 级"回调成功"，而这条日志是唯一线索。
    """
    stub.body = _REJECTED
    assert _notify(stub, settings) is False
    assert len(stub.requests) == 1, "不受理的情况重试没有意义"


def test_401_is_not_retried(stub, settings):
    """token 不匹配 → 发 1 次就停（配置错了不会自己好）。"""
    stub.status = 401
    stub.body = {"code": 10002, "message": "内部令牌不匹配"}
    assert _notify(stub, settings) is False
    assert len(stub.requests) == 1


def test_4xx_is_not_retried(stub, settings):
    """契约不符（字段名/类型）→ 重试还是同一个结果。"""
    stub.status = 400
    stub.body = {"code": 10001, "message": "参数错误"}
    assert _notify(stub, settings) is False
    assert len(stub.requests) == 1


def test_5xx_is_retried(monkeypatch, stub, settings):
    """5xx → 对面那一刻可能正在重启，退避重试到上限。"""
    monkeypatch.setattr(service, "_CALLBACK_BACKOFF_SECONDS", (0.0, 0.0))
    stub.status = 503
    stub.body = {"code": 50000, "message": "暂时不可用"}
    assert _notify(stub, settings) is False
    assert len(stub.requests) == service.CALLBACK_ATTEMPTS


def test_5xx_recovers_on_a_later_attempt(monkeypatch, stub, settings):
    """第 2 次成功 → 整体算成功（重试的意义就在这）。

    反面例子是"重试只是把同一个失败再来两遍"—— 那种重试没有价值。
    """
    monkeypatch.setattr(service, "_CALLBACK_BACKOFF_SECONDS", (0.0, 0.0))
    stub.fail_first = 1  # 第一次 503，第二次正常

    assert _notify(stub, settings) is True
    assert len(stub.requests) == 2


# ============================================================ 向量化（embedding）

def _embedding_settings(embedding_stub) -> Settings:
    """一个配了 embedding 的 Settings，data_dir 指向共享测试库。"""
    from tests.embedding_stub import EmbeddingsStub

    return Settings(
        internal_token="test-internal-token-0123456789",
        data_dir=get_settings().data_dir,
        java_base_url="http://127.0.0.1:8081",
        embedding_provider="openai",
        embedding_model="stub-embed",
        embedding_base_url=embedding_stub.base_url,
    )


def test_ingest_with_embedding_writes_vectors(tmp_path, stub, embedding_stub):
    """embedding 配了 → 切片落库时**带上向量**，回调 READY。"""
    doc = _write_doc(tmp_path)
    settings = _embedding_settings(embedding_stub)
    service.process(_ingest_payload(stub, doc.as_uri()), settings, "trace-ingest-vec")

    rows = db.visible_rows(settings.db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert rows, "切片一条都没落库"
    assert all(row["vector"] is not None for row in rows), "embedding 配了，每条切片都该有向量"
    assert stub.payloads[0]["status"] == "READY"


def test_ingest_embedding_failure_fails_doc_without_writing_chunks(tmp_path, stub, embedding_stub):
    """★ embedding 失败 → 整篇 FAILED，且**一行切片都不写**。

    这是"向量化在落库之前"那条顺序的正面证据：宁可整篇失败重投，
    也不要"切片进库了、向量却没有"的半成品（那会让向量通道静默召回不到）。
    """
    doc = _write_doc(tmp_path)
    settings = _embedding_settings(embedding_stub)
    embedding_stub.status = 500  # 上游挂了

    service.process(_ingest_payload(stub, doc.as_uri(), doc_id="9004"), settings, None)

    assert stub.payloads[0]["status"] == "FAILED"
    assert "embedding" in stub.payloads[0]["errorMessage"]
    rows = db.visible_rows(settings.db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert rows == [], "embedding 失败时不该留下任何切片"


def test_ingest_without_embedding_leaves_vector_null(tmp_path, stub, settings):
    """provider=none（默认）→ 切片照常落库，但 `vector` 为 NULL（向量通道自动跳过它）。"""
    doc = _write_doc(tmp_path)
    service.process(_ingest_payload(stub, doc.as_uri(), doc_id="9005"), settings, None)

    rows = db.visible_rows(settings.db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert all(row["vector"] is None for row in rows)
    assert stub.payloads[0]["status"] == "READY"
