"""LLM provider 的抽象 —— 与 `app/embedding/` 同一套思路。

【现在的两个实现】
| `KB_AI_LLM_PROVIDER` | 实现 | 说明 |
|-|-|-|
| `none`（默认） | `NoneLlmProvider` | 明确报 503 的插槽。**唯一的作用**就是让"没有这个能力"响亮地说出来 |
| `openai` | `OpenAiCompatLlmProvider` | OpenAI 兼容的 `POST /chat/completions` 流式（2026-10-17 接入） |

另外有一条容易看漏的规则：`none` 时**若请求头带齐了 `X-Ai-*`（每用户 Key）**，
仍然走真实现 —— 见 `build_provider` 的注释（那是待定项 ⑬ 方案 A 能生效的前提）。

【为什么不造假 provider（固定回复 / 随机文本）】
**这是最坏的一种假实现**：假向量只是让检索变差，假答案会**直接骗到看演示的人**，
而且它长得跟真答案一模一样、还能被"看起来挺合理"糊过去。
所以 2026-10-16 那一轮宁可只留一个 503 的插槽，也不放一个会说话的桩进主干。
测试里当然要用桩 provider —— 但那是在 `tests/` 里，靠依赖覆盖注入，不进产品路径。

【接下一个实现时要改哪些地方】
  1. 写实现类（`stream_answer`），照着 `openai_compat.py` 的形状；
  2. 把名字加进 `config.KNOWN_LLM_PROVIDERS`，并在 `Settings.validate()` 里校验它需要的配置；
  3. 在 `build_provider` 里加一个分支。
  `api/chat.py` 与 `chat/pipeline.py` **一行都不用改** —— 它们只依赖下面这个接口。
"""

from __future__ import annotations

from abc import ABC, abstractmethod
from typing import TYPE_CHECKING, Iterator, Sequence

if TYPE_CHECKING:  # 只为类型标注，避免运行期循环 import
    from ..config import Settings
    from ..schemas import ChatHistoryItem, Segment
    from .credentials import LlmCredential


class LlmProvider(ABC):
    """流式生成答案。

    **只有 `stream_answer` 一个必需方法**，没有再拆出 `grade`：
    顺着"本轮只有 none 一个实现"这个事实走 —— 接口上的每个方法都必须有人调、
    有人测，否则它只是看起来完整。等真接上模型、`grade` 有了真实调用点时再加，
    那时候加才知道它该是什么签名（同步还是流式、要不要把检索结果一起给进去）。
    """

    #: 实现名，进日志用
    name: str = "unnamed"

    @property
    @abstractmethod
    def configured(self) -> bool:
        """是否真的可用。`none` 返回 False，调用方据此决定要不要开流。"""

    @abstractmethod
    def stream_answer(
        self,
        *,
        question: str,
        segments: Sequence["Segment"],
        history: Sequence["ChatHistoryItem"],
        temperature: float | None = None,
    ) -> Iterator[str]:
        """逐段产出答案文本。

        返回**同步**迭代器而不是 async 生成器，是与本服务其它出站调用保持一致的取舍
        （`ingest/service.py` 的回调也是同步 httpx）：为了流式而引入一套 async 客户端，
        会让"同步 sqlite 读 + 同步出站"这套简单结构多出一个并发模型，
        而收益只是省几个线程。真要换 async 时，改的是实现类和 `api/chat.py` 的
        `StreamingResponse` 传参，接口形状不变。
        """


def build_provider(settings: "Settings", credential: "LlmCredential") -> LlmProvider:
    """按配置 + 本次请求的凭据产出 provider。

    未知取值在 `Settings.validate()` 就被挡下了，这里只做分派。

    【`llm_provider=none` 但请求带了完整 `X-Ai-*` 时，**仍然走真实现**】
    这条是 2026-10-17 接上实现类时定下的，理由很具体：`KB_AI_LLM_PROVIDER`
    回答的是"本服务部署了哪个实现/协议"，而不是"允不允许用模型"。
    待定项 ⑬ 的方案 A 是"Java 在出站请求头里代传每用户的 Key"——
    如果 `none` 会把这把 Key 拦掉，那方案 A 就永远只对"服务端也配了一把系统级 Key"
    的部署有效，而每用户配置这个功能等于白做（症状还是 503，且报错说"本服务没有实现类"）。

    反过来也守住了：**没有凭据时仍然是那个明确报错的 `none` 实现**，
    启动时的能力探测（空凭据）与 `/health` 的口径都不变。
    """
    # 局部 import：实现类依赖 `errors`，而 `errors` 间接依赖 `tracing`/`config`。
    from .null_provider import NoneLlmProvider
    from .openai_compat import OpenAiCompatLlmProvider

    if settings.llm_provider == "openai":
        return OpenAiCompatLlmProvider(
            credential,
            timeout_seconds=settings.llm_timeout_seconds,
            reasoning_effort=settings.llm_reasoning_effort,
        )
    if settings.llm_provider == "none":
        # 请求头带来了完整凭据 = 调用方明确要求用自己的那把（⑬ 方案 A）
        if credential.configured:
            return OpenAiCompatLlmProvider(
            credential,
            timeout_seconds=settings.llm_timeout_seconds,
            reasoning_effort=settings.llm_reasoning_effort,
        )
        return NoneLlmProvider(credential=credential)
    raise RuntimeError(f"未实现的 llm provider：{settings.llm_provider}")
