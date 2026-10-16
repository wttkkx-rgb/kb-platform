"""未配置 embedding 时的 provider：调用即抛 503，附带"该去配什么"。

这个类的**全部价值**就是那条错误信息。它要回答三个问题：
  1. 现在是什么状态？（向量检索未启用）
  2. 为什么这次请求失败？（不是参数错、不是 Java 的锅）
  3. 怎么才能用上？（配哪几项、文档哪一节）

写不清的话，看到 503 的人第一反应会是"kb-ai 挂了"或者去翻 Java 的代码。
"""

from __future__ import annotations

from ..errors import not_configured
from .base import EmbeddingProvider

_MESSAGE = (
    "向量检索未启用：kb-ai 当前的 KB_AI_EMBEDDING_PROVIDER=none，"
    "没有任何 embedding 实现（这是 2026-10-16 的阶段性选择，不是故障）。"
    "本轮只有 bm25 模式可用；retrievalMode 传 vector / hybrid 会得到这个 503。"
    "要启用向量检索，见 kb-ai/README.md 的「接入 embedding」一节"
    "（需实现 app/embedding 下的 provider 并配置 KB_AI_EMBEDDING_*）。"
)


class NullEmbeddingProvider(EmbeddingProvider):
    name = "none"

    @property
    def dimension(self) -> int | None:
        return None

    @property
    def configured(self) -> bool:
        return False

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        raise not_configured(_MESSAGE, error="embedding_not_configured")

    def embed_query(self, text: str) -> list[float]:
        raise not_configured(_MESSAGE, error="embedding_not_configured")
