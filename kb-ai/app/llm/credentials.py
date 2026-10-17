"""每用户 LLM 凭据的来源（待定项 ⑬ 的**方案 A**：Java 出站时通过请求头代传）。

【为什么把"凭据从哪来"单独放一个文件】
⑬ 有三种方案（A Java 代传 / B kb-ai 反查 Java / C 全站一把系统 Key），
而**只有 A 和 B 的差别会渗进接口形状**。把解析集中在这里之后：
换 B 只需要改本文件的 `from_headers` 换成一个"拿 userId 去调 Java 内部接口"的函数，
`chat/pipeline.py` 与 `llm/base.py` 一行都不动 —— 这是刻意的设计，不是巧合。

【本文件最要紧的一条：不许泄漏明文 Key】
三个地方都要管住，少一个就等于没管：

  1. **`__repr__`**：dataclass 默认的 repr 会把每个字段打出来。只要有人在
     异常路径上 `logger.warning("凭据不对 %s", credential)`、或者它进了堆栈
     traceback（FastAPI 的 500 处理器会 `logger.exception`），Key 就落进日志文件了。
     所以这里显式覆写 repr，只给打码值。
  2. **`masked()` 只留前 3 后 4**：与 Java 侧 `§3.8.4` 的打码口径**一致**。
     不一致的坏处是排查时要记两套规则（"Java 日志里那 7 个字符是同一把 Key 吗"）。
  3. **本模块不打任何日志**。"收到凭据了"这种日志的收益极低，
     而它一旦写成 `logger.debug("key=%s", key)`，就永久留在了代码里。
     要排查"有没有收到"看 `source` 字段即可（它进 INFO 日志，但不含 Key）。

【为什么不从 body 拿】
Java 侧 `⑬` 的倾向就是走请求头，理由是不进 body、也就不容易顺手落进
"请求体快照"这类排查日志。这里照办。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import TYPE_CHECKING, Mapping

if TYPE_CHECKING:  # 只为类型标注：config 会 import 本模块的常量，运行期循环 import
    from ..config import Settings

#: 三个头的名字。改这里必须双方同步 —— Java 侧在 `AiClient` 的出站拦截器里写这几个键，
#: 而**名字写错不会报错**：只会安静地变成"用户没配 Key"，报 40006/503，
#: 排查方向会从"头名字不对"偏到"用户是不是没配"（这一类偏差本项目已踩过多次）。
API_KEY_HEADER = "X-Ai-Api-Key"
BASE_URL_HEADER = "X-Ai-Base-Url"
MODEL_HEADER = "X-Ai-Model"

#: 打码阈值：短于它就不留头尾（留了就差不多等于明文）。与 Java §3.8.4 同口径。
_MASK_MIN_LEN = 12

#: `source` 的取值。它进日志，用来回答"这次用的是谁给的凭据"。
SOURCE_REQUEST_HEADER = "request-header"
SOURCE_SYSTEM = "system"
SOURCE_NONE = "none"


def mask(secret: str) -> str:
    """打码。前 3 后 4，中间省略号；短串整体隐去。"""
    if not secret:
        return ""
    if len(secret) < _MASK_MIN_LEN:
        return "***"
    return f"{secret[:3]}…{secret[-4:]}"


@dataclass(frozen=True)
class LlmCredential:
    """一次调用要用的模型凭据。**不可变**，避免被下游顺手改掉。"""

    api_key: str = ""
    base_url: str = ""
    model: str = ""
    source: str = SOURCE_NONE

    @property
    def configured(self) -> bool:
        """`base_url` + `model` 齐了就算可用。

        【为什么 `api_key` 不是必需项 —— 这两行原先写反了】
        我一开始把三个都写成必需，但**本地推理服务**（vLLM / Ollama 的 OpenAI 兼容口）
        通常不要 Key。要求 Key 必填会把"本地模型"这条完全合法的路径判成未配置，
        而症状是"配了还是 503"，排查方向会从"校验写错了"偏到"是不是没启动"。
        （这个不一致是单测 `test_partial_headers_are_not_configured` 抓出来的：
        它的断言按文档写、实现按"三个都要"，两边对不上。）

        真正的鉴权失败由 provider 自己报（401 是上游的事），不该在这里提前拦。
        """
        return bool(self.base_url and self.model)

    def masked(self) -> str:
        """给日志用的一句话。**它就是本类唯一允许外泄的形态。**"""
        return (
            f"source={self.source} baseUrl={self.base_url or '-'} "
            f"model={self.model or '-'} apiKey={mask(self.api_key) or '-'}"
        )

    def __repr__(self) -> str:
        # 覆写它**不是风格问题**：默认 repr 会打出 api_key，
        # 而它只要出现在任何一次 logger/exception 输出里就落到磁盘上了。
        # 详见模块注释第 1 条。
        return f"LlmCredential({self.masked()})"

    __str__ = __repr__


def from_headers(headers: Mapping[str, str]) -> LlmCredential:
    """从请求头解析凭据。**大小写不敏感**：HTTP 头名本来就不区分大小写，
    而不同客户端（Java 的 RestClient / curl / 浏览器）发送时的大小写并不一致。"""
    lowered = {str(key).lower(): value for key, value in headers.items()}

    def pick(header: str) -> str:
        return (lowered.get(header.lower()) or "").strip()

    api_key = pick(API_KEY_HEADER)
    base_url = pick(BASE_URL_HEADER)
    model = pick(MODEL_HEADER)
    if not (api_key or base_url or model):
        return LlmCredential()
    return LlmCredential(
        api_key=api_key,
        base_url=base_url,
        model=model,
        source=SOURCE_REQUEST_HEADER,
    )


def system_credential(settings: "Settings") -> LlmCredential:
    """系统级凭据（`KB_AI_LLM_*`）。`llm_provider=none` 时返回空凭据。

    【为什么单独抽成一个函数，而不是在需要的地方各拼一次】
    2026-10-17 接上真实现时踩到的：`main.py` 的启动探测与 `/health` 各自
    `build_provider(settings, LlmCredential())` —— 传的是**空凭据**，
    于是"系统级配了 openai"也照样报 `configured: false`。
    症状是 `/health` 长期撒谎，而**真机验收脚本正是靠这个字段决定断言哪一支**，
    结果四条断言按"没模型"去跑、报了一堆假失败。
    → 结论：**能力探测必须走与真实请求同一条装配逻辑**，否则它探的不是生产路径。
    """
    if settings.llm_provider == "none":
        # `none` 的含义是"没有系统级默认"，不是"禁止用模型"（每用户 Key 走请求头那条路）
        return LlmCredential()
    return LlmCredential(
        api_key=settings.llm_api_key,
        base_url=settings.llm_base_url,
        model=settings.llm_model,
        source=SOURCE_SYSTEM,
    )
