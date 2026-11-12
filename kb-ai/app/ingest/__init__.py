"""文档处理：解析 → 切片 → 向量化 → 回调。

【为什么不在这里导出 `parse` 这个名字（踩过的坑）】
`app/ingest/parse.py` 既是一个**子模块**，里面又有一个同名**函数** `parse`。
原先这里写的是 `from .parse import parse`，于是包属性 `app.ingest.parse` 被那个
**函数**覆盖了 —— 之后任何 `from . import parse as parser` 拿到的都是函数，
调用 `parser.parse(...)` 直接 `AttributeError: 'function' object has no attribute 'parse'`。

这个坑特别能骗人：静态看过去的写法完全正常，而且**只有真正跑一次 ingest 才会暴露**
（本项目的 ingest 路径第一次被执行时才炸出来，之前 40+ 条单测全绿）。
所以这里把函数导出成 `parse_document`，让 `app.ingest.parse` 永远是那个模块。
"""

from .chunk import Chunk, split
from .parse import Block, ParsedDocument
from .parse import parse as parse_document
from .jobs import new_task_id
from .service import process

__all__ = ["Block", "Chunk", "ParsedDocument", "new_task_id", "parse_document", "process", "split"]
