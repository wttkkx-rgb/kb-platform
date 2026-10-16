"""LLM provider 的抽象 —— 与 `app/embedding/` 同一套思路。

【为什么这一轮只写接口 + 一个"明确报错"的实现】
`/ai/chat` 的 `grade`（上下文够不够）与 `answer`（带引用生成）必须调模型，
而本机现状是：**项目里不存在任何系统级 LLM 凭据**
（Java 的 `kb.ai` 只有 `base-url` / 超时 / `crypto-key`；唯一的模型凭据是
`user_ai_config` 里每用户那把，而"kb-ai 怎么拿到它"= 待定项 ⑬ 还没定）。

那就只有两条路可走：
  - 接一个真 provider：做不到 —— 没有 Key，写了也验证不了，
    而"写了但没跑通"的代码在这个项目里等于不存在；
  - 造一个假 provider（固定回复 / 随机文本）：**这是最坏的一种假实现**。
    它比假向量更糟 —— 假向量只是让检索变差，假答案会**直接骗到看演示的人**，
    而且它长得跟真答案一模一样、还能被"看起来挺合理"糊过去。

所以这一轮的价值就是那条 503：把"没有这个能力"这件事**响亮地说出来**，
并告诉排查的人该配哪一项。等 Key 到位（⑬ 定下来）再补实现类。

【接真实现时要改哪些地方】
  1. 写一个实现类（`stream_answer`），典型是 OpenAI 兼容的 `POST /v1/chat/completions`
     带 `stream: true`，用 `httpx` 的流式响应逐块 yield 文本增量；
  2. 把它的名字加进 `config.KNOWN_LLM_PROVIDERS`，并在 `Settings.validate()` 里
     校验它需要的配置（model / base_url / api_key）非空；
  3. 在 `app/llm/__init__.py` 的 `build_provider` 里加一个分支。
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
    """
    # 局部 import：`null_provider` 依赖 `errors`，而 `errors` 间接依赖 `tracing`/`config`。
    from .null_provider import NoneLlmProvider

    if settings.llm_provider == "none":
        return NoneLlmProvider(credential=credential)
    raise RuntimeError(f"未实现的 llm provider：{settings.llm_provider}")
