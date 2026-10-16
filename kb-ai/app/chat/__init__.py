"""`/ai/chat` 的事件序列层。

`pipeline.py` 才是有内容的那一个（事件怎么产生）；
本文件只负责把这个包的两三个名字暴露出去。
"""

from .pipeline import (
    NO_CONTEXT_CODE,
    NO_CONTEXT_TEXT,
    SNIPPET_MAX_CHARS,
    STAGE_TEXTS,
    fallback_message_id,
    stream_events,
)

__all__ = [
    "NO_CONTEXT_CODE",
    "NO_CONTEXT_TEXT",
    "SNIPPET_MAX_CHARS",
    "STAGE_TEXTS",
    "fallback_message_id",
    "stream_events",
]
