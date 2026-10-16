"""SSE 帧化 —— 只此一处负责把事件变成字节。

【为什么不各接口自己拼字符串】
SSE 的格式看着简单（`event:` / `data:` / 空行），但它有两条**错了不会报错、
只会表现成"前端偶发不显示"**的规则，散着写迟早有人漏掉其中一条：

  1. **`data:` 必须是单行。** 一个帧里可以有多个 `data:` 行，
     但它们会被**用 `\\n` 拼起来**当成同一份数据。所以正文里若含真换行，
     必须让它落在一个 `data:` 行内部 —— 而 JSON 序列化天然做到这点
     （`\\n` 会被转义成 `\\\\n`）。**手拼字符串就做不到**，这正是本模块存在的理由。
  2. **帧必须以空行结束。** 少了它，客户端会一直等下一行 ——
     表现是"第一个事件到了、后面的全没到"，或者两个事件被粘成一个。
     这不是"格式瑕疵"，是流直接坏掉。

`frame()` 里那两行 assert 是**故意的**：它们把上面两条从"注释里的规矩"
变成"可被测试钉住的不变量"。任何一个 assert 被绕过，测试里都有一条对应的用例变红。

【和 nginx 的关系（本链路当下没人读这个头，但还是要发）】
`X-Accel-Buffering: no` 是给**直接反代 kb-ai 的 nginx** 看的（让它别把整条流攒完再发）。
本机这套部署里 nginx 的 `location = /api/ai/chat` 已经显式 `proxy_buffering off`，
而且它反代的是 Java（8081）不是 kb-ai —— 所以这个头现在确实没有人读。
留着它的理由很具体：权威文档 §4.1 写的生产地址是 compose 里的 `http://kb-ai:8000`，
那种部署形态下 nginx 可能直接前置 kb-ai，届时少这个头就会莫名其妙"不流式"。
"""

from __future__ import annotations

import json
from typing import Any

#: SSE 的 Content-Type。**必须是这个** ——
#: 写成 `application/json` 或漏掉，浏览器的 EventSource / 前端 fetch 解析器
#: 都不会按事件流处理（fetch 那侧表现为一次性拿到全部内容）。
SSE_MEDIA_TYPE = "text/event-stream"


def sse_headers() -> dict[str, str]:
    """SSE 响应头。

    `no-transform` 而不是 `Content-Encoding: identity`：后者看着像"声明不压缩"，
    实际是**声明响应体就是未编码的 identity 编码**，有些客户端/代理会据此走一条
    不同的解析路径；而"请中间层不要压缩或改写"这件事的正确表达是 `no-transform`。
    （nginx 那边已经有 `gzip off`，这是第二层。）
    """
    return {
        # 事件流是"一次请求、内容持续变化"，中间任何缓存都在帮倒忙
        "Cache-Control": "no-cache, no-transform",
        # 显式关掉代理层缓冲（理由见模块注释）
        "X-Accel-Buffering": "no",
    }


def frame(event: str, payload: Any) -> str:
    """产出一个完整的 SSE 帧（含结尾空行）。

    `payload` 会被 `json.dumps(ensure_ascii=False)` 序列化：
    `ensure_ascii=False` 让中文以原样字节发出（Java 侧只搬字节不解析，
    保持可读对排查更友好），而它**不会**引入换行 —— JSON 字符串里的换行
    统一被转义成 `\\n`，所以"一行 data"这个不变量由序列化器保证。
    """
    # event 名进协议头，含换行会伪造出额外字段；含冒号会把自己变成带 field 的形态。
    assert event and "\n" not in event and "\r" not in event and ":" not in event, (
        f"非法的事件名：{event!r}（不能为空、不能含换行或冒号）"
    )

    line = json.dumps(payload, ensure_ascii=False)
    # 这条 assert 是"别把手拼的字符串塞进 payload"的守门人 ——
    # payload 是对象，不是预先序列化好的字符串。真含裸换行说明有人绕过了 json.dumps。
    assert "\n" not in line and "\r" not in line, (
        "data: 行里出现了换行 —— SSE 的 data 必须单行，请把内容作为对象传进来由这里序列化"
    )

    return f"event: {event}\ndata: {line}\n\n"


def comment(text: str) -> str:
    """SSE 注释帧（`:` 开头），客户端会忽略。

    用途是**心跳**：Agent 多轮检索 + 生成可能要十几秒，
    而中间任何一层（nginx `proxy_read_timeout`、浏览器、公司网关）都可能因为
    "这个连接这么长时间一个字节都没动"而断开。定期发一个注释帧就能把连接养住。
    """
    assert "\n" not in text and "\r" not in text, "注释帧同样必须单行"
    return f": {text}\n\n"
