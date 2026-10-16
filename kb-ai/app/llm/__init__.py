"""LLM 层。见 `base.py` 的模块注释 —— 本轮只有一个"未配置就报错"的实现。"""

from .base import LlmProvider, build_provider
from .credentials import (
    API_KEY_HEADER,
    BASE_URL_HEADER,
    MODEL_HEADER,
    LlmCredential,
    mask,
)
from .null_provider import NoneLlmProvider

__all__ = [
    "API_KEY_HEADER",
    "BASE_URL_HEADER",
    "MODEL_HEADER",
    "LlmCredential",
    "LlmProvider",
    "NoneLlmProvider",
    "build_provider",
    "mask",
]
