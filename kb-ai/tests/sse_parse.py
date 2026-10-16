"""一个最小的 SSE 客户端解析器，**按 EventSource 的规则**实现。

为什么测试里要自己写一个而不是直接看字符串：
帧化的两条致命规则（`data:` 必须单行、帧必须空行结尾）"错了不会报错"，
只会让客户端解析出错误的东西或干脆卡住。用一个按规范写的解析器把整条流还原成
事件列表，断言就变成"客户端能不能正确还原"，而不是"我数对了几个 \\n"。

（放成独立模块而不是各自抄一份：`test_sse.py` 与 `test_chat_api.py` 都要用它，
两份实现迟早会漂移 —— 而那正是本项目反复吃过的亏。）
"""

from __future__ import annotations

import json


def parse_sse(text: str) -> list[tuple[str, object]]:
    """解析规则（W3C EventSource 的切面）：

    - 空行分帧；
    - `event:` 给事件名，缺省是 `message`；
    - 同一帧里多个 `data:` 行**用 `\\n` 拼起来**（这条最容易写错：
      它不是"每个 data 各是一个事件"）；
    - `:` 开头是注释帧，客户端忽略；
    - 没有 `data:` 的帧不产生事件。
    """
    events: list[tuple[str, object]] = []
    for block in text.split("\n\n"):
        if not block.strip():
            continue
        name = "message"
        data_lines: list[str] = []
        for line in block.split("\n"):
            if line.startswith(":"):
                continue
            if ":" not in line:
                continue
            field, _, value = line.partition(":")
            # 规范：冒号后紧跟的一个空格要去掉（只去一个）
            value = value[1:] if value.startswith(" ") else value
            if field == "event":
                name = value
            elif field == "data":
                data_lines.append(value)
        if data_lines:
            events.append((name, json.loads("\n".join(data_lines))))
    return events


def event_names(text: str) -> list[str]:
    return [name for name, _ in parse_sse(text)]
