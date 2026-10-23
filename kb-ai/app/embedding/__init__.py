"""Embedding 层。两个实现：明确报错的 `none`、OpenAI 兼容的 `openai`（见 `base.py`）。"""

from .base import EmbeddingProvider, build_provider
from .null_provider import NullEmbeddingProvider
from .openai_compat import OpenAiCompatEmbeddingProvider

__all__ = ["EmbeddingProvider", "NullEmbeddingProvider", "OpenAiCompatEmbeddingProvider", "build_provider"]
