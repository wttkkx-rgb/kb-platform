"""SSE 帧化的单测。

【这里的断言针对的是"客户端会怎么解析"，不是"字符串长什么样"】
帧化有两条错了不报错、只表现成"前端偶发不显示"的规则（见 app/sse.py 的模块注释）。
所以核心用例 `test_a_stream_round_trips_through_a_client_side_parser` 干脆**照着
EventSource 的解析规则手写一个最小解析器**，把整条流解析回事件列表 ——
这样断言的是"能被正确还原"，而不是"这里少了一个 \\n 我看不出来"。

另外每条规则都配一个"改坏就变红"的用例（见 tests/README 里的变异清单）：
  - 去掉结尾空行 → `test_frame_ends_with_a_blank_line` 红，且 round-trip 用例也红；
  - 把 ensure_ascii 打开 → `test_chinese_is_not_escaped` 红
    （**注意**：它不会让 round-trip 红，因为转义后的中文照样能被 json 解回来 ——
    也就是说"只做 round-trip"是不够的，必须单独钉住"发出去的是可读中文"）；
  - json.dumps 加 indent → `test_frame_is_exactly_two_lines` 红。
"""

from __future__ import annotations

import pytest

from app import sse
from tests.sse_parse import parse_sse


def _parse(text: str) -> list[tuple[str, object]]:
    """别名 —— 解析器本体放在 `tests/sse_parse.py`，与 `test_chat_api.py` 共用一份
    （两份实现迟早漂移，那正是本项目反复吃过的亏）。"""
    return parse_sse(text)


# ---------------------------------------------------------------- 结构

def test_frame_is_exactly_two_lines():
    """一帧就是 `event:` + `data:` + 一个空行。

    注意 `split("\\n")` 会把结尾的两个 `\\n` 拆成两个空串 —— 以 `"\\n\\n"` 结尾的
    字符串一定以 `["", ""]` 收尾。所以期望是 4 项而不是 3 项
    （这条我第一版就写错了，是跑出来才发现的）。

    这条同时是"没人给 json.dumps 加 indent/pretty 参数"的守门人 ——
    加了之后帧会变成很多行，而多行 data 会被客户端拼起来，看着像"内容里多了制表符"。
    """
    text = sse.frame("delta", {"text": "年假按工龄计算"})
    assert text.split("\n") == ["event: delta", 'data: {"text": "年假按工龄计算"}', "", ""]
    assert text.count("\n") == 3


def test_frame_ends_with_a_blank_line():
    """少了结尾空行 = 客户端一直等这一帧结束 → 表现是"第一个事件到了、后面的全没到"。"""
    assert sse.frame("delta", {"text": "x"}).endswith("\n\n")


def test_multiline_text_stays_on_one_data_line():
    """正文里的换行必须落在同一条 `data:` 行内部（由 JSON 转义保证），
    而不是真的换行 —— 真的换行会凭空多出一条 `data:` 行，
    客户端拼起来会多一个 `\\n`，内容悄悄变了。"""
    payload = {"text": "第一行\n第二行\r\n第三行"}
    text = sse.frame("delta", payload)
    assert text.count("\n") == 3  # event 行 + data 行 + 结尾空行
    assert _parse(text) == [("delta", payload)]


def test_chinese_is_not_escaped():
    """`ensure_ascii=False`：中文原样发出去。

    **这条必须单独存在**：round-trip 用例在 ensure_ascii=True 时**也是绿的**
    （转义成 \\u5e74\\u5047 照样能解回"年假"），所以"能解回来"并不能证明
    "发出去的中文可读"。而 Java 侧只搬字节不解析，日志里看到的将是
    一大串 \\uXXXX —— 排查时要多绕一步。
    """
    text = sse.frame("delta", {"text": "年假"})
    assert "年假" in text
    assert "\\u" not in text


def test_a_stream_round_trips_through_a_client_side_parser():
    """整条流能被客户端解析回同样的事件列表（含正文里有换行的那种）。"""
    expected = [
        ("start", {"sessionId": "s1", "messageId": "m1", "traceId": "t1"}),
        ("stage", {"stage": "retrieving", "text": "正在检索知识库…"}),
        ("delta", {"text": "第一行\n第二行"}),
        ("done", {"messageId": "m1", "latencyMs": 3, "rejected": False, "finishReason": "stop"}),
    ]
    text = "".join(sse.frame(name, payload) for name, payload in expected)
    assert _parse(text) == expected


# ---------------------------------------------------------------- 非法输入

@pytest.mark.parametrize("bad", ["", "bad\nname", "bad\rname", "bad:name"])
def test_illegal_event_names_are_rejected(bad: str):
    """事件名进协议头：含换行能伪造出额外字段，含冒号会把自己变成带 field 的形态。"""
    with pytest.raises(AssertionError):
        sse.frame(bad, {"text": "x"})


def test_comment_is_single_line_and_parses_as_nothing():
    """心跳注释帧：客户端会忽略它，所以解析结果里不该冒出东西。"""
    assert sse.comment("ping") == ": ping\n\n"
    assert _parse(sse.comment("ping")) == []


def test_headers_turn_off_buffering_and_transform():
    headers = sse.sse_headers()
    assert headers["X-Accel-Buffering"] == "no"
    assert "no-cache" in headers["Cache-Control"]
    # no-transform 才是"请中间层别压缩/改写"的正确表达（不是 Content-Encoding: identity）
    assert "no-transform" in headers["Cache-Control"]
    assert sse.SSE_MEDIA_TYPE == "text/event-stream"
