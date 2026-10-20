"""存储层：切片库（sqlite）+ 检索（BM25，可见子集上做）。"""

from .db import (
    PurgeResult,
    connect,
    count_document,
    get_chunk,
    init_schema,
    purge_kb,
    replace_document,
    segment_id_for,
    summary,
    visible_rows,
)

__all__ = [
    "PurgeResult",
    "connect",
    "count_document",
    "get_chunk",
    "init_schema",
    "purge_kb",
    "replace_document",
    "segment_id_for",
    "summary",
    "visible_rows",
]
