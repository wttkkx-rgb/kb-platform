"""薄壳：真正的桩在 `tools/verify/lib/llm_stub.py`（单测与真机脚本共用一份）。

【为什么要 import 而不是各写一份】
两份 SSE 桩 = 两份"帧怎么切"的理解，迟早漂移成"单测绿、真机红"或反过来。
这个项目已经在 SSE 解析器上踩过一次（`kb_ai_live.py` 与 `chat_stream.py` 共用一份）。
代价是本目录依赖仓库布局（`kb-ai/` 与 `tools/` 同级），路径不对时下面会直接报错并说清原因。
"""

from __future__ import annotations

import pathlib
import sys

_LIB = pathlib.Path(__file__).resolve().parents[2] / "tools" / "verify" / "lib"
if not (_LIB / "llm_stub.py").exists():  # 报错要指出"该在哪"，而不是一个 ImportError
    raise RuntimeError(
        f"找不到共享的 LLM 桩：{_LIB / 'llm_stub.py'}\n"
        "它应该在仓库的 tools/verify/lib/ 下（单测与真机脚本共用）。"
    )
if str(_LIB) not in sys.path:
    sys.path.insert(0, str(_LIB))

from llm_stub import OpenAiStub, sse_bytes  # noqa: E402

__all__ = ["OpenAiStub", "sse_bytes"]
