"""Reject untrusted callers before reading data, queuing tasks or using models."""
import pytest
from fastapi.testclient import TestClient

from app.config import INTERNAL_TOKEN_HEADER, get_settings
from tests.conftest import insert_chunk


@pytest.fixture
def anonymous_client():
    from app.main import app
    with TestClient(app, raise_server_exceptions=False) as client:
        yield client


INGEST = {
    "docId": "9001", "kbId": "5001", "fileUrl": "http://127.0.0.1/not-fetched.txt",
    "fileType": "txt", "docTitle": "private", "deptId": "1001", "indexVersion": 1,
    "callbackUrl": "http://127.0.0.1/not-called",
}
QUERY = {"question": "年假", "deptIds": ["1001"], "kbIds": ["5001"], "retrievalMode": "bm25"}
ROUTES = [
    ("POST", "/ai/ingest", INGEST),
    ("POST", "/ai/retrieve", QUERY),
    ("POST", "/ai/chat", QUERY),
    ("GET", "/ai/segment/seg-private", None),
    ("POST", "/ai/purge", {"kbId": "5001"}),
]


@pytest.mark.parametrize("method,path,payload", ROUTES)
@pytest.mark.parametrize("token", [None, "", "wrong-token", b"caf\xe9-invalid"])
def test_untrusted_calls_never_reach_business(anonymous_client, db_path, monkeypatch, method, path, payload, token):
    from app.api import chat, ingest, retrieve
    from app.store import db
    insert_chunk(db_path, "seg-private", doc_id="9001", content="confidential-content")

    def forbidden(*args, **kwargs):
        raise RuntimeError("Unauthenticated request reached business code")

    monkeypatch.setattr(ingest.service, "process", forbidden)
    monkeypatch.setattr(retrieve, "search", forbidden)
    monkeypatch.setattr(chat, "search", forbidden)
    monkeypatch.setattr(db, "get_chunk", forbidden)
    monkeypatch.setattr(db, "purge_kb", forbidden)
    headers = {"X-Trace-Id": "auth-regression"}
    if token is not None:
        headers[INTERNAL_TOKEN_HEADER] = token
    response = anonymous_client.request(
        method, path, headers=headers, **({"json": payload} if payload is not None else {}),
    )
    assert response.status_code == 401, response.text
    assert response.json()["error"] == "unauthorized"
    assert response.json()["traceId"] == "auth-regression"
    assert response.headers["X-Trace-Id"] == "auth-regression"
    assert "confidential-content" not in response.text
    assert db.count_document(db_path, "9001") == 1


@pytest.mark.parametrize("method,path,payload", ROUTES)
def test_valid_service_identity_reaches_business(anonymous_client, monkeypatch, method, path, payload):
    from app.api import ingest
    monkeypatch.setattr(ingest.service, "process", lambda *args: None)
    response = anonymous_client.request(
        method, path, **({"json": payload} if payload is not None else {}),
        headers={INTERNAL_TOKEN_HEADER: get_settings().internal_token},
    )
    assert response.status_code == (404 if method == "GET" else 200), response.text


def test_health_remains_public(anonymous_client):
    response = anonymous_client.get("/health")
    assert response.status_code == 200
    assert response.json()["status"] == "UP"
