"""凭据模块的单测。

【这个文件里最要紧的一条是 `test_repr_never_contains_the_raw_key`】
"不许泄漏明文 Key"是项目红线，而**默认的 dataclass repr 会把 Key 打出来** ——
它不需要任何刻意操作就会泄：一次 `logger.warning("凭据不对 %s", credential)`、
或者它出现在任何一次异常堆栈里（`logger.exception` 会把局部变量打进去），
Key 就落到磁盘上了。所以这条断言是防"有人把 `__repr__` 删掉"的守门人。

同族的第二条：`masked()` 的口径要与 Java `§3.8.4` 一致（前 3 后 4），
否则排查时要记两套规则 —— "Java 日志里那 7 个字符和 kb-ai 日志里的是同一把吗"。
"""

from __future__ import annotations

from app.llm.credentials import (
    API_KEY_HEADER,
    BASE_URL_HEADER,
    MODEL_HEADER,
    SOURCE_NONE,
    SOURCE_REQUEST_HEADER,
    LlmCredential,
    from_headers,
    mask,
)

_RAW_KEY = "sk-real-machine-test-key-3f2a"


# ---------------------------------------------------------------- 打码

def test_mask_keeps_three_and_four():
    assert mask(_RAW_KEY) == "sk-…3f2a"


def test_short_secret_is_fully_hidden():
    """短串留头留尾差不多等于明文，所以整体隐去。"""
    assert mask("sk-abc") == "***"
    assert mask("") == ""


# ---------------------------------------------------------------- 不许泄漏

def test_repr_never_contains_the_raw_key():
    credential = LlmCredential(
        api_key=_RAW_KEY, base_url="https://api.example.com/v1", model="deepseek-chat"
    )
    for text in (repr(credential), str(credential), f"{credential}"):
        assert _RAW_KEY not in text, "凭据的字符串形态里出现了明文 Key —— 这就是泄漏路径"
        assert "sk-…3f2a" in text, "打码值应当在里面（不然什么都不显示，排查时没用）"


def test_masked_never_contains_the_raw_key():
    credential = LlmCredential(api_key=_RAW_KEY, base_url="u", model="m")
    assert _RAW_KEY not in credential.masked()
    # 打码只打 Key，base_url / model 要原样留着 —— 它们是排查时唯一有用的信息
    assert "baseUrl=u" in credential.masked()
    assert "model=m" in credential.masked()


# ---------------------------------------------------------------- 解析

def test_header_names_are_the_contract():
    """这三个字符串就是跨语言契约本身。改名必须双方同步，所以钉在这里。"""
    assert (API_KEY_HEADER, BASE_URL_HEADER, MODEL_HEADER) == (
        "X-Ai-Api-Key",
        "X-Ai-Base-Url",
        "X-Ai-Model",
    )


def test_from_headers_is_case_insensitive():
    """HTTP 头名不区分大小写，而不同客户端发出去的大小写并不一致。"""
    credential = from_headers(
        {
            "x-ai-api-key": _RAW_KEY,
            "X-AI-BASE-URL": "https://api.example.com/v1",
            "X-Ai-Model": "deepseek-chat",
        }
    )
    assert credential.configured
    assert credential.source == SOURCE_REQUEST_HEADER


def test_no_headers_means_no_credential():
    credential = from_headers({})
    assert credential.source == SOURCE_NONE
    assert not credential.configured


def test_partial_headers_are_not_configured():
    """只给 Key 不算配全。

    **本地推理服务**（vLLM / Ollama 的 OpenAI 兼容口）通常不要 Key，
    所以"三个都要有"这条不能反过来写成"有 Key 就算配好" ——
    否则本地模型这条合法路径会被判成未配置。
    """
    assert not from_headers({API_KEY_HEADER: _RAW_KEY}).configured
    assert not from_headers({BASE_URL_HEADER: "http://localhost:11434/v1"}).configured
    assert from_headers(
        {BASE_URL_HEADER: "http://localhost:11434/v1", MODEL_HEADER: "qwen2.5"}
    ).configured


def test_whitespace_only_headers_count_as_absent():
    credential = from_headers({API_KEY_HEADER: "   ", BASE_URL_HEADER: " ", MODEL_HEADER: ""})
    assert credential.source == SOURCE_NONE
    assert not credential.configured
