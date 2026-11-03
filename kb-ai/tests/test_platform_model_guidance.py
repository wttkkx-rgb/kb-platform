"""缺少共享模型配置时，不再引导员工填写个人密钥。"""
import pytest

from app.llm.credentials import LlmCredential, SOURCE_REQUEST_HEADER
from app.llm.null_provider import not_configured_message


@pytest.mark.parametrize("credential", [None, LlmCredential(), LlmCredential(
    api_key="sk-platform-secret-123456789", source=SOURCE_REQUEST_HEADER,
)])
def test_missing_model_directs_employee_to_administrator_without_secret_metadata(credential):
    message = not_configured_message(credential)
    assert "管理员" in message
    assert "平台" in message
    assert "每用户配置" not in message
    assert "sk-platform-secret-123456789" not in message
    assert "123456789" not in message
    assert "sk-" not in message


@pytest.mark.parametrize("status,stream_error", [(401, False), (500, False), (200, True)])
def test_upstream_errors_do_not_expose_shared_secret_or_provider_body(
    client, db_path, llm_stub, caplog, status, stream_error,
):
    import json
    from tests.conftest import insert_chunk

    key = "sk-platform-private-123456789"
    raw_error = {"message": f"Incorrect API key: {key}; {key[:15]}...; private-provider-detail"}
    wire = [("data: " + json.dumps({"error": raw_error}) + "\n\n").encode()]
    llm_stub.reset(status=status, wire=wire if stream_error else None)
    llm_stub.error_body = json.dumps({"error": raw_error}).encode()
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="员工每年有五天年假。")
    response = client.post("/ai/chat", json={
        "question": "年假有几天", "deptIds": ["1001"], "kbIds": ["5001"], "retrievalMode": "bm25",
    }, headers={"X-Ai-Api-Key": key, "X-Ai-Base-Url": llm_stub.base_url, "X-Ai-Model": "stub"})
    assert response.status_code == 200
    assert "event: error" in response.text
    assert "管理员" in response.text
    for output in (response.text, caplog.text):
        assert key not in output
        assert key[:15] not in output
        assert "private-provider-detail" not in output
        assert "sk-…6789" not in output


@pytest.mark.parametrize("error_type", ["timeout", "connect"])
def test_transport_errors_do_not_expose_platform_key_hint(monkeypatch, error_type):
    import httpx
    from app.errors import ApiError
    from app.llm.openai_compat import OpenAiCompatLlmProvider

    def fail(*args, **kwargs):
        error = httpx.ReadTimeout if error_type == "timeout" else httpx.ConnectError
        raise error("upstream transport failed")

    monkeypatch.setattr(httpx, "stream", fail)
    provider = OpenAiCompatLlmProvider(LlmCredential(
        api_key="sk-platform-private-123456789", base_url="http://127.0.0.1:11434/v1", model="stub",
    ))
    with pytest.raises(ApiError) as caught:
        list(provider.stream_answer(question="q", segments=[], history=[]))
    assert "管理员" in caught.value.message
    assert "sk-" not in caught.value.message
