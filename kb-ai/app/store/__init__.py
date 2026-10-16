"""存储层：切片库（sqlite）+ 检索（BM25，可见子集上做）。"""

from .db import (
    connect,
    count_document,
    init_schema,
    purge_document,
    replace_document,
    segment_id_for,
    summary,
    visible_rows,
)

__all__ = [
    "connect",
    "count_document",
    "init_schema",
    "purge_document",
    "replace_document",
    "segment_id_for",
    "summary",
    "visible_rows",
]
