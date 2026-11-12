"""OpenAI 兼容 embedding provider（`app/embedding/openai_compat.py`）的测试。

【这个文件测的是"会静默出错"的地方，不是"能不能调通"】
  1. 请求体/端点拼错（模型名、/v1 少一层）；
  2. 上游拒绝时把明文 Key 回显进日志/响应；
  3. 响应 `data` 与入参条数对不上、或顺序乱（按 index 排序的对错）；
  4. 批大小边界（一条请求塞不下几千个向量）。

桩是真 HTTP + 真 JSON（见 `tests/embedding_stub.py`）。
"""

from __future__ import annotations

import pytest

from app.config import Settings
from app.errors import ApiError
from app.embedding.openai_compat import DEFAULT_BATCH_SIZE, OpenAiCompatEmbeddingProvider, endpoint_url

_KEY = "sk-test-1234567890abcd"


@pytest.fixture
def stub():
    from tests.embedding_stub import EmbeddingsStub

    _stub = EmbeddingsStub().start()
    try:
        yield _stub
    finally:
        _stub.stop()


def _settings(stub, **over) -> Settings:
    base = dict(
        internal_token="test-internal-token-0123456789",
        embedding_provider="openai",
        embedding_model="stub-embed",
        embedding_base_url=stub.base_url,
    )
    base.update(over)
    return Settings(**base)


def _provider(stub, **settings_over) -> OpenAiCompatEmbeddingProvider:
    return OpenAiCompatEmbeddingProvider(_settings(stub, **settings_over))


# ============================================================ 基本行为

def test_embed_query_sends_openai_compatible_request(stub):
    provider = _provider(stub)
    vec = provider.embed_query("年假有几天")
    assert isinstance(vec, list) and len(vec) == 8
    assert provider.dimension == 8

    request = stub.last
    assert request["path"] == "/v1/embeddings"
    assert request["body"]["model"] == "stub-embed"
    assert request["body"]["input"] == ["年假有几天"]


def test_embed_documents_returns_vectors_in_order(stub):
    provider = _provider(stub)
    vectors = provider.embed_documents(["甲", "乙", "丙"])
    assert len(vectors) == 3
    assert all(len(v) == 8 for v in vectors)
    # 顺序必须与入参一致（index 排序的结果）
    assert vectors[0] == provider.embed_query("甲")
    assert vectors[2] == provider.embed_query("丙")


def test_dimension_is_none_until_first_call():
    from app.config import Settings as _S

    provider = OpenAiCompatEmbeddingProvider(
        _S(internal_token="x" * 16, embedding_provider="openai",
           embedding_model="m", embedding_base_url="http://127.0.0.1:1/v1")
    )
    assert provider.dimension is None


def test_no_authorization_header_when_key_is_empty(stub):
    # 本地推理服务（Ollama）通常不要 Key —— 不发 Authorization（而不是发个空的 Bearer）
    _provider(stub, embedding_api_key="").embed_query("x")
    assert "authorization" not in stub.last["headers"]


def test_authorization_header_when_key_is_set(stub):
    _provider(stub, embedding_api_key=_KEY).embed_query("x")
    assert stub.last["headers"]["authorization"] == f"Bearer {_KEY}"


def test_batches_documents(stub):
    provider = OpenAiCompatEmbeddingProvider(_settings(stub), batch_size=2)
    vectors = provider.embed_documents(["a", "b", "c", "d", "e"])
    assert len(vectors) == 5
    assert len(stub.seen) == 3, "5 条按批大小 2 应拆成 3 批（2+2+1）"
    assert [req["body"]["input"] for req in stub.seen] == [["a", "b"], ["c", "d"], ["e"]]


# ============================================================ 端点

@pytest.mark.parametrize(
    ("base", "expected"),
    [
        ("http://127.0.0.1:11434/v1", "http://127.0.0.1:11434/v1/embeddings"),
        ("http://127.0.0.1:11434", "http://127.0.0.1:11434/v1/embeddings"),
        ("http://127.0.0.1:11434/v1/embeddings", "http://127.0.0.1:11434/v1/embeddings"),
    ],
)
def test_endpoint_url(base, expected):
    assert endpoint_url(base) == expected


# ============================================================ 失败形态

def test_upstream_401_is_502_and_never_echoes_the_plaintext_key(stub):
    stub.reset(status=401)
    with pytest.raises(ApiError) as info:
        _provider(stub, embedding_api_key=_KEY).embed_query("x")

    message = info.value.message
    assert info.value.status_code == 502
    assert "401" in message
    assert _KEY not in message, "明文 Key 不许进任何响应/日志"
    assert "sk-…abcd" not in message, "员工可见的向量错误不回显共享密钥提示"


@pytest.mark.parametrize("status", [401, 500])
def test_embedding_error_body_cannot_expose_shared_key(stub, status):
    stub.reset(status=status)
    stub.error_body = ("Incorrect API key: " + _KEY + "; private-provider-detail").encode()
    with pytest.raises(ApiError) as caught:
        _provider(stub, embedding_api_key=_KEY).embed_query("x")
    assert _KEY not in caught.value.message
    assert "private-provider-detail" not in caught.value.message
    assert "sk-…abcd" not in caught.value.message


def test_upstream_404_hint_points_at_base_url(stub):
    stub.reset(status=404)
    with pytest.raises(ApiError) as info:
        _provider(stub).embed_query("x")
    assert "base_url" in info.value.message


def test_timeout_is_504(stub):
    # 用连不上的地址触发 connect 超时（3s 太慢，把 result 地址换成未监听的端口即可）
    provider = OpenAiCompatEmbeddingProvider(
        _settings(stub, embedding_base_url="http://127.0.0.1:9/v1")
    )
    with pytest.raises(ApiError) as info:
        provider.embed_query("x")
    assert info.value.status_code in (504, 502)  # connect refused 在 httpx 里可能是 ConnectError（502）
    assert info.value.error in ("embedding_upstream_timeout", "embedding_upstream_unreachable")


def test_missing_data_is_502(stub):
    stub.respond = lambda body: {"object": "list", "data": [], "model": None, "usage": {}}
    with pytest.raises(ApiError) as info:
        _provider(stub).embed_query("x")
    assert info.value.status_code == 502
    assert info.value.error == "embedding_bad_response"


def test_out_of_order_data_is_reordered_by_index(stub):
    # 上游不保证顺序时，按 index 排回来 —— 一旦反向就错位
    def respond(body):
        inputs = body["input"]
        data = [
            {"index": 1, "embedding": [0.0] * 8},
            {"index": 0, "embedding": [9.9] * 8},
        ]
        return {"object": "list", "data": data, "model": None, "usage": {}}

    stub.respond = respond
    vectors = _provider(stub).embed_documents(["零", "九"])
    assert vectors[0] == [9.9] * 8
    assert vectors[1] == [0.0] * 8


# ============================================================ 配置校验

def test_configured_requires_base_url_and_model_but_not_key(stub):
    assert _provider(stub).configured is True
    assert _provider(stub, embedding_api_key="").configured is True
    assert _provider(stub, embedding_model="").configured is False
    assert _provider(stub, embedding_base_url="").configured is False


def test_none_provider_is_not_configured():
    from app.embedding import build_provider

    settings = Settings(internal_token="x" * 16, embedding_provider="none")
    assert build_provider(settings).configured is False
    assert build_provider(settings).name == "none"
