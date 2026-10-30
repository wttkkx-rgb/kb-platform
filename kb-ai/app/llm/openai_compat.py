"""OpenAI 兼容的 `POST {base_url}/chat/completions` 流式实现（`KB_AI_LLM_PROVIDER=openai`）。

【为什么是一个"OpenAI 兼容"而不是"某一家"的实现】
平台上每用户的配置是 `base_url` + `model` + `api_key` 三项（`user_ai_config`），
"测试连接"打的是 `GET /models` —— 那套形状就是 OpenAI 的。所以一处实现能同时覆盖
OpenAI / DeepSeek / 通义 / 火山 / vLLM / Ollama（本地）等等，**不需要为每家写一个类**。
真遇到不兼容的，再加一个实现类，`api/chat.py` 与 `chat/pipeline.py` 一行都不用改。

【为什么不引 `openai` SDK】
本服务只用一个端点、一种帧格式，而 SDK 会带来：它自己的重试策略（我们**不能**重试，
见下）、它自己的异常层级（要再翻译成 `ApiError`）、以及一个会随版本漂移的依赖。
用 `httpx` 的流式响应手写这 40 行，反而是**更少**的未知。

【一律不重试 —— 判据还是"重发安不安全"】
走到这里时，SSE 流已经开给浏览器了（`api/chat.py` 是"先检查能力再开流"），
几段正文可能已经落进用户的气泡。此时重发一次生成请求，等于把两段答案拼在一起，
而前端看到的是"说到一半突然从头开始"。所以：
  - 连接期失败（连不上 / DNS / connect 超时）→ **报错**，不重试；
  - 读到一半失败（read 超时 / 连接中断）→ **报错并保留已输出正文**（`chat/pipeline.py` 负责保留）。
`callback`（ingest 的 `#36`）之所以能重试，是因为那边重发是幂等的（Java 有幂等判据）；
这里不幂等 —— 重试会真的多算一次、多花一次钱。

【报错里不许出现明文 Key】
上游拒绝时最容易做错的事，是把请求头原样回显到日志/响应里。
所以所有异常构造都只用 `LlmCredential.masked()`（前 3 后 4，与 Java §3.8.4 同口径），
而**本模块不打任何"请求详情"级别的日志**（`credentials.py` 的模块注释里写过同一条）。
"""

from __future__ import annotations

import json
import logging
from typing import Any, Iterator, Sequence

import httpx

from ..errors import ApiError
from ..schemas import ChatHistoryItem, Segment
from .base import LlmProvider
from .credentials import LlmCredential
from .prompt import build_messages

logger = logging.getLogger(__name__)

#: 读超时。它是"两个增量之间的最长间隔"，不是整段回答的总时长 ——
#: 流式响应里 httpx 的 read timeout 是逐次读的，所以 60s 只意味着
#: "上游 60 秒一个字都没吐"才算超时，长回答不会被它掐断。
DEFAULT_TIMEOUT_SECONDS = 60.0

#: 连接超时单独给 3s（同 Java 侧 `kb.ai.connect-timeout` 的口径）：
#: 连不上要**尽快**失败，让调用方拿到 40002 而不是干等一分钟。
CONNECT_TIMEOUT_SECONDS = 3.0

#: 上游错误体的截断长度。它的用途是"让人一眼看出是 Key 错了还是模型名错了"，
#: 不是把上游的整个 JSON（可能几百 KB）搬进我们的响应和 Java 的日志。
_ERROR_SNIPPET_MAX = 300

#: 默认温度。**宁低不高**：这是"依据资料回答"的场景，temperature 高了会开始编。
#: 调用方（前端）传了就用它传的。
DEFAULT_TEMPERATURE = 0.2

#: OpenAI 流式响应的结束标记。
_DONE = "[DONE]"


class OpenAiCompatLlmProvider(LlmProvider):
    """OpenAI 兼容的流式 provider。"""

    name = "openai"

    def __init__(
        self,
        credential: LlmCredential,
        *,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
        reasoning_effort: str | None = None,
    ) -> None:
        self._credential = credential
        self._timeout = httpx.Timeout(timeout_seconds, connect=CONNECT_TIMEOUT_SECONDS)
        # 空串与 None 同义：**不发**这个字段（保持上游默认）。
        # 见 `config.Settings.llm_reasoning_effort` 的注释 —— 各家接受的取值不一样，
        # 写死一个"none"会让别的上游 400，而那个错要到第一次问答才出现。
        self._reasoning_effort = (reasoning_effort or "").strip() or None

    @property
    def configured(self) -> bool:
        """`base_url` + `model` 齐了就算可用（`api_key` 可空，本地推理服务通常不要）。
        判定就在 `LlmCredential.configured` 一处，这里只转达。"""
        return self._credential.configured

    @property
    def credential_source(self) -> str:
        return self._credential.source

    def stream_answer(
        self,
        *,
        question: str,
        segments: Sequence[Segment],
        history: Sequence[ChatHistoryItem],
        temperature: float | None = None,
    ) -> Iterator[str]:
        payload = self._payload(question=question, segments=segments, history=history, temperature=temperature)
        url = endpoint_url(self._credential.base_url)
        emitted = 0

        try:
            with httpx.stream(
                "POST", url, json=payload, headers=self._headers(), timeout=self._timeout
            ) as response:
                if response.status_code != 200:
                    raise self._rejected(url, response)

                for content in _deltas(response):
                    emitted += 1
                    yield content
        except httpx.TimeoutException as exc:
            # 连不上 vs 读到一半，用户的感受不同，但对我们都一样：这一轮答不出来了。
            # **保留已经 yield 出去的内容** 由调用方处理（pipeline 会先发 error 再收尾）。
            raise ApiError(
                504,
                "llm_upstream_timeout",
                f"等待模型服务超时（{url}）；本次调用 {self._credential.masked()}",
            ) from exc
        except httpx.HTTPError as exc:
            raise ApiError(
                502,
                "llm_upstream_unreachable",
                f"连不上模型服务（{url}，{type(exc).__name__}）；"
                f"本次调用 {self._credential.masked()}",
            ) from exc

        if emitted == 0:
            # **这是一次静默失效的入口**：上游 200、帧也读完了，但一个增量都没有。
            # 不拦的话，结果是一条"成功但没有正文"的回答 —— 前端一个空气泡、
            # 库里一行空 assistant，而没有任何一处报错。宁可判成失败。
            raise ApiError(
                502,
                "llm_empty_answer",
                f"模型服务返回了 200，但流里没有任何正文增量（{url}）；"
                "常见原因是模型名不对、或该端点不支持 stream",
            )

    # ------------------------------------------------------------------ 请求

    def _payload(
        self,
        *,
        question: str,
        segments: Sequence[Segment],
        history: Sequence[ChatHistoryItem],
        temperature: float | None,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "model": self._credential.model,
            "messages": build_messages(question=question, segments=segments, history=history),
            "stream": True,
            "temperature": DEFAULT_TEMPERATURE if temperature is None else temperature,
        }
        if self._reasoning_effort:
            # 只在这一项被显式配置时才出现。它是 OpenAI 的标准参数，**不是"关思考"的
            # 通用开关** —— 本机实测（Ollama + qwen3:4b）`"none"` 会把思考文本从
            # `reasoning` 字段搬进 `content`，正文变成思考腔。实测表见
            # `config.Settings.llm_reasoning_effort`。
            payload["reasoning_effort"] = self._reasoning_effort
        return payload

    def _headers(self) -> dict[str, str]:
        headers = {"content-type": "application/json", "accept": "text/event-stream"}
        if self._credential.api_key:
            # 没有 Key 时**不发**这个头（而不是发一个空的 Bearer）：
            # 某些自建服务会因为"存在 Authorization 头但值为空"直接 401。
            headers["authorization"] = f"Bearer {self._credential.api_key}"
        return headers

    def _rejected(self, url: str, response: httpx.Response) -> ApiError:
        """把上游的非 200 翻成 `ApiError`。

        统一 502（而不是把上游的 401 原样抛出去）：契约里只有 `40001`/`40002`
        两个由 Python 侧产生的错误码（§3.6.5），状态码只影响日志里的那一行。
        **读错误体要放在 try 里**：读的时候也可能超时/断开。
        """
        snippet = ""
        try:
            snippet = response.read().decode("utf-8", "replace").strip()[:_ERROR_SNIPPET_MAX]
        except httpx.HTTPError as exc:  # 连错误体都读不到，就当没有
            snippet = f"（错误体读取失败：{type(exc).__name__}）"

        hint = {
            401: "上游拒绝了这把 Key",
            403: "上游拒绝了这个模型 / 这组权限",
            404: "路径不对 —— 检查 base_url 是不是漏了 /v1 或多了一层",
            429: "上游限流或余额不足",
        }.get(response.status_code, "上游返回了非 200")

        return ApiError(
            502,
            "llm_upstream_rejected",
            f"{hint}（HTTP {response.status_code}，{url}）；"
            f"本次调用 {self._credential.masked()}；上游原文：{snippet or '（空）'}",
        )


# ---------------------------------------------------------------------- 端点与解析

def endpoint_url(base_url: str) -> str:
    """把用户填的 `base_url` 补成完整端点。

    三种常见填法都要能用 —— 用户在界面上填的是"服务地址"，不是"端点"，
    而**填错的表现是 404**（`_rejected` 里对 404 专门写了提示）：

        https://api.openai.com/v1          → …/v1/chat/completions
        https://api.deepseek.com           → …/v1/chat/completions
        http://127.0.0.1:11434/v1/chat/completions → 原样用

    刻意**不猜**"有没有 /v1"以外的变体（比如 Azure 的 `deployments/<name>/chat/completions`）：
    猜错的后果比"让用户填全"更绕。真需要时由调用方把完整端点填进 base_url。
    """
    base = (base_url or "").strip().rstrip("/")
    if base.endswith("/chat/completions"):
        return base
    if base.endswith("/v1"):
        return base + "/chat/completions"
    return base + "/v1/chat/completions"


def _deltas(response: httpx.Response) -> Iterator[str]:
    """从一个 SSE 响应里逐条产出正文增量。

    这个解析器要忍受真实世界里出现过的东西，**每一条都有对应测试**：
      - 事件之间用空行分隔；`data:` 后面可能没有空格（`data:{...}`）；
      - `: ping` 之类的注释行（有些网关用来保活）；
      - `event: xxx` / `id: xxx` 等非 `data:` 字段 —— 忽略；
      - `data: [DONE]` 终止符；
      - 显式 `finish_reason=stop` 也可正常结束；没有结束信号的 EOF 不能算成功；
      - 长度截断、内容审核或不支持的工具调用终止必须报错，保留此前输出、不重试；
      - **一拍里塞两个事件、或者一个事件跨两次 TCP 读**（由 `iter_lines()` 负责按行切开，
        所以跨块的问题在它那一层就解决了 —— 但仍然要有一条测试钉住，因为它取决于
        httpx 的实现，而那是我们可以换掉的东西）；
      - JSON 解不出来（上游塞了非标准帧）→ **跳过并计数**，不中断整条流：
        为一条坏帧把一次可用的回答变成失败，代价太大。
    """
    skipped = 0
    stopped = False
    for raw in response.iter_lines():
        line = raw.strip()
        if not line or line.startswith(":"):
            continue
        if not line.startswith("data:"):
            continue

        payload = line[5:].strip()
        if payload == _DONE:
            return
        try:
            event = json.loads(payload)
        except ValueError:
            skipped += 1
            continue

        # 有些上游在 200 的流里发 `{"error": {...}}`（限流、内容审核）。
        # 这种帧不是"答案的一部分"，必须变成失败而不是被当成空增量丢掉。
        error = event.get("error") if isinstance(event, dict) else None
        if error:
            raise ApiError(502, "llm_upstream_error", f"上游在流内返回了错误：{str(error)[:_ERROR_SNIPPET_MAX]}")

        # 某些兼容服务不发 [DONE]，但会显式发 stop；两种正常收尾均支持。
        # length 等终止原因不能被后续的 [DONE] 掩盖，否则半句话也会记成成功。
        choices = event.get("choices") if isinstance(event, dict) else None
        first = choices[0] if isinstance(choices, list) and choices else None
        reason = first.get("finish_reason") if isinstance(first, dict) else None
        if reason is not None:
            if reason == "stop":
                stopped = True
            elif reason == "length":
                raise ApiError(502, "llm_answer_truncated", "模型回答达到输出长度限制，答案可能不完整，已保留部分内容")
            elif reason == "content_filter":
                raise ApiError(502, "llm_output_blocked", "模型服务因内容审核终止回答，已保留此前输出")
            else:
                # 不把上游任意字符串原样写进前端错误信息，也不执行模型返回的工具调用。
                raise ApiError(502, "llm_unsupported_finish_reason", "模型返回了当前问答不支持的结束类型")

        for content in _contents(event):
            yield content

    if skipped:
        logger.warning("模型流里有 %d 个非 JSON 的 data 帧被跳过（不影响已产出的正文）", skipped)
    if not stopped:
        raise ApiError(502, "llm_stream_incomplete", "模型连接在正常结束标记前断开，答案可能不完整，已保留部分内容")


def _contents(event: Any) -> Iterator[str]:
    """从一个 `data:` JSON 里取出正文增量。取不到就是空（这类帧是合法的）。"""
    if not isinstance(event, dict):
        return
    choices = event.get("choices")
    if not isinstance(choices, list) or not choices:
        # 只有 `usage` 的收尾帧、或上游的私有心跳帧
        return
    first = choices[0]
    if not isinstance(first, dict):
        return
    delta = first.get("delta")
    if not isinstance(delta, dict):
        return
    content = delta.get("content")
    if isinstance(content, str) and content:
        yield content
