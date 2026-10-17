"""`none` 这个 LLM 实现的存在意义**就是**把 503 抛出来。

与 `app/embedding/null_provider.py` 同一套理由（假实现会污染），但后果更重：
假向量只是让检索变差，**假答案会直接骗到看演示的人**。
所以这里不返回任何文本，一个字符都不返回。

它**理论上不可达**：`api/chat.py` 在开流之前就检查 `configured`，
未配置时直接 503（那比"流已经开始、再从流里发一个 error 事件"对调用方有用得多 ——
Java 拿 HTTP 状态码可以决定给浏览器的状态，而流内错误只能当"已开始"处理）。
留着方法体里的报错是为了**万一**哪天有人绕过前置检查时，得到一个明确的失败
而不是 `AttributeError`。

【503 的文案由 `not_configured_message()` 一处产出】
因为这个消息要同时说清三件事（现状 / 本次请求带了什么凭据 / 怎么修），
而"本次请求带了什么"只有 API 层知道。让它成为唯一的产出点，
就不会出现"前置检查的报错"和"provider 抛出的报错"两套说辞。
"""

from __future__ import annotations

from typing import Iterator, Sequence

from ..errors import not_configured
from .base import LlmProvider
from .credentials import SOURCE_NONE, SOURCE_REQUEST_HEADER, LlmCredential


def not_configured_message(credential: LlmCredential | None, llm_provider: str = "none") -> str:
    """503 的正文。**测试要断言它的关键字** —— 一条不被人读的报错等于没有报错。

    分两种情况说，因为排查方向完全不同：
      - **请求头带了一部分**（比如有 `X-Ai-Api-Key` 但没有 `X-Ai-Base-Url`）：
        真实现已经就位（`KB_AI_LLM_PROVIDER=openai`），这条 503 是"凭据不完整"，
        该去查 Java 的出站是否漏传、或用户的配置是否只存了一半；
      - **压根没凭据**：系统级没配、请求也没带，该去配环境变量或让用户在界面上填。

    混成一句话的后果是：Java 明明把 Key 传下来了，看到 503 的人还在查"是不是没配 Key"。
    """
    if credential is not None and credential.source == SOURCE_REQUEST_HEADER:
        head = (
            "请求头里的模型配置**不完整**（需要 X-Ai-Base-Url + X-Ai-Model，"
            "X-Ai-Api-Key 可空），所以无法调用模型。"
        )
    else:
        head = (
            f"本服务当前未接任何大模型（KB_AI_LLM_PROVIDER={llm_provider}），无法生成答案。"
            "**检索与拒答路径不受影响** —— 只有「有依据、要生成」这一步需要模型。"
        )

    credential_line = credential.masked() if credential is not None else f"source={SOURCE_NONE}"
    return (
        f"{head}本次请求的凭据：{credential_line}。"
        "两条路：① 由 Java 在出站请求里带 X-Ai-Api-Key / X-Ai-Base-Url / X-Ai-Model"
        "（待定项 ⑬ 的方案 A，每用户配置生效的那条）；"
        "② 配系统级 KB_AI_LLM_PROVIDER=openai + KB_AI_LLM_MODEL + KB_AI_LLM_BASE_URL"
        "（+ 可选的 KB_AI_LLM_API_KEY）。详见 kb-ai/README.md 的「接入大模型」一节。"
    )


class NoneLlmProvider(LlmProvider):
    """未配置的 provider。`configured=False` 让调用方在开流前就拦住。"""

    name = "none"

    def __init__(self, credential: LlmCredential | None = None) -> None:
        # 存下来只为让 503 的消息能说清"是没配系统级 Key、还是 Java 没把用户的 Key 传下来" ——
        # 这两种情况排查方向完全不同。**不打日志、不参与任何序列化。**
        self._credential = credential or LlmCredential()

    @property
    def configured(self) -> bool:
        return False

    @property
    def credential_source(self) -> str:
        return self._credential.source

    def stream_answer(
        self,
        *,
        question: str,
        segments: Sequence[object],
        history: Sequence[object],
        temperature: float | None = None,
    ) -> Iterator[str]:
        raise not_configured(
            not_configured_message(self._credential), error="llm_not_configured"
        )
