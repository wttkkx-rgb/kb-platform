"""LLM 层。见 `base.py` 的模块注释 —— 两个实现：明确报错的 `none`、OpenAI 兼容的 `openai`。"""

from .base import LlmProvider, build_provider
from .credentials import (
    API_KEY_HEADER,
    BASE_URL_HEADER,
    MODEL_HEADER,
    LlmCredential,
    mask,
)
from .null_provider import NoneLlmProvider
from .openai_compat import OpenAiCompatLlmProvider, endpoint_url
from .prompt import SYSTEM_PROMPT, build_messages

__all__ = [
    "API_KEY_HEADER",
    "BASE_URL_HEADER",
    "MODEL_HEADER",
    "SYSTEM_PROMPT",
    "LlmCredential",
    "LlmProvider",
    "NoneLlmProvider",
    "OpenAiCompatLlmProvider",
    "build_messages",
    "build_provider",
    "endpoint_url",
    "mask",
]
