"""Embedding 层。见 `base.py` 的模块注释 —— 本轮只有一个"未配置就报错"的实现。"""

from .base import EmbeddingProvider, build_provider
from .null_provider import NullEmbeddingProvider

__all__ = ["EmbeddingProvider", "NullEmbeddingProvider", "build_provider"]
