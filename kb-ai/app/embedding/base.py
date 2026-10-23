"""Embedding provider 的抽象。

【为什么不做"先用随机向量顶着"的假实现】
假向量的危害不是"效果差"，而是**污染**：

  - 检索看起来"有结果"（返回了几条、还带分数），与"真的检索到了"在界面上一模一样，
    演示时基本发现不了；
  - 等接上真模型，库里已经混进一批按假向量写进去的记录。清不干净 ——
    你不知道哪些是按假向量写的（除非每条都记一个 provider 版本，而那又是另一套东西）；
  - 最糟的是它会让"向量检索已通"这个判断失去证据：一切看起来都对。

"明确报错"没有任何这种后遗症：配好 provider 之后，库里从头就是对的。
所以 `none` 这个实现的存在意义**就是**把 503 抛出来。

【已实现的 provider（2026-10-23）】
  - `openai`（`app/embedding/openai_compat.py`）：OpenAI 兼容 `/v1/embeddings`，
    本机用 Ollama 的 `qwen3-embedding:4b`，零新依赖。

【再接一个新的 provider 时要改哪些地方】
  1. 写一个实现类（`embed_documents` / `embed_query`）；备选形态：`onnxruntime` +
     `tokenizers` 跑 `bge-small-zh-v1.5`（约 95MB，**不需要 torch**，但要下载模型文件）；
  2. 把它的名字加进 `config.KNOWN_EMBEDDING_PROVIDERS`（`validate()` 会校验它的必要配置
     非空：model / base_url / api_key，本地方案可把后两项留空，届时按需调整校验）；
  3. 在 `build_provider` 里加一个分支。
  ingest 与 retrieve 两侧**一行都不用改** —— 它们只依赖下面这个接口。
"""

from __future__ import annotations

from abc import ABC, abstractmethod
from typing import TYPE_CHECKING

if TYPE_CHECKING:  # 只为类型标注，避免运行期循环 import
    from ..config import Settings


class EmbeddingProvider(ABC):
    """把文本变成向量。

    两个方法而不是一个，是因为**文档侧与查询侧可能要用不同的前缀**：
    bge 系列要求检索查询加 `"为这个句子生成表示以用于检索相关文章："` 这类指令前缀，
    而文档侧不加。合成一个方法，实现方就没地方区分这件事了 ——
    而用错了不会报错，只是召回质量悄悄变差。
    """

    #: 实现名，进日志用
    name: str = "unnamed"

    @property
    @abstractmethod
    def dimension(self) -> int | None:
        """向量维度。未确定时（比如远程 API 还没探过）返回 None。"""

    @abstractmethod
    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        """批量向量化**文档**（入库侧）。返回顺序必须与入参一一对应。"""

    @abstractmethod
    def embed_query(self, text: str) -> list[float]:
        """向量化**查询**（检索侧）。"""

    @property
    def configured(self) -> bool:
        """是否真的可用。未配置的实现返回 False，调用方据此决定要不要走向量通道。"""
        return True


def build_provider(settings: "Settings") -> EmbeddingProvider:
    """按配置产出 provider。未知取值在 `Settings.validate()` 就被挡下了，这里只做分派。"""
    # 局部 import：`null_provider` 依赖 `errors`，而 `errors` 间接依赖 `tracing`／`config`。
    # 放在函数里可以避免模块级循环 import（config 不该知道 errors 的存在）。
    from .null_provider import NullEmbeddingProvider
    from .openai_compat import OpenAiCompatEmbeddingProvider

    if settings.embedding_provider == "none":
        return NullEmbeddingProvider()
    if settings.embedding_provider == "openai":
        return OpenAiCompatEmbeddingProvider(settings)
    raise RuntimeError(f"未实现的 embedding provider：{settings.embedding_provider}")
