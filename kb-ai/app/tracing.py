"""traceId：取值规则、透传、日志注入。

【为什么这里的规则是"抄一份 Java 的实现"，而不是各自定义】
权威文档 §1.2 / §4.4 要求 `X-Trace-Id` 从 浏览器 → Java → Python 全程透传。
两侧对"什么算合规"的判断一旦不一致，就会出现「Java 认为合规、Python 判定不合规
→ Python 换了一个新值」——于是 Java 的日志有前半段、Python 的日志是另一条链路，
而两边看起来都很正常。所以这里的白名单与长度上限**逐字对齐**
`common/trace/TraceId.java`：

  - 允许字符 `[A-Za-z0-9._-]`
  - 长度上限 64（对齐 `ai_retrieval_log.trace_id VARCHAR(64)`）
  - 不合规就**丢掉重生成**，不抛异常（三处调用方的处置方式不同，见 Java 那段注释）

【为什么用 contextvars 而不是全局变量】
本服务是 async 的：同一个事件循环里会并发处理多个请求。用模块级变量存 traceId，
A 请求的日志会打上 B 请求的 traceId —— 比没有 traceId 更糟（会把人引到错误的链路上）。
`contextvars` 在 asyncio 下每个 task 拿到自己的副本，这才是对的工具。
"""

from __future__ import annotations

import contextvars
import logging
import uuid

from .config import TRACE_ID_ALLOWED, TRACE_ID_MAX_LEN

logger = logging.getLogger(__name__)

_trace_id: contextvars.ContextVar[str | None] = contextvars.ContextVar("trace_id", default=None)


def sanitize(raw: str | None) -> str | None:
    """校验并规范化外部传入的 traceId。

    合规 → 去掉首尾空白后的值；不合规 → `None`（**调用方自己决定是丢弃还是改用别的**）。

    Java 侧同样是"返回 null 而不抛异常"，理由是同一件事：三个调用方的处置方式
    完全不同（入口换掉、出站不带、上报回落到头里那个），硬抛异常会逼它们在一个
    本来不是错误的分支上写 try/except。
    """
    if raw is None:
        return None
    value = raw.strip()
    if not value or len(value) > TRACE_ID_MAX_LEN:
        return None
    if any(ch not in TRACE_ID_ALLOWED for ch in value):
        return None
    return value


def generate() -> str:
    """生成一个新的 traceId：16 位十六进制（与 Java 的 UUID 前 16 位同构）。"""
    return uuid.uuid4().hex[:16]


def resolve(incoming: str | None) -> str:
    """入口用：合规就沿用，否则新生成一个。"""
    trusted = sanitize(incoming)
    if trusted is not None:
        return trusted
    if incoming:  # 刻意不打印原值 —— 那正是可能被用来伪造日志的内容
        logger.warning("上游传来的 X-Trace-Id 不合规（长度=%d），已改用服务端生成的值", len(incoming))
    return generate()


def current() -> str | None:
    return _trace_id.get()


def bind(trace_id: str) -> contextvars.Token:
    return _trace_id.set(trace_id)


def unbind(token: contextvars.Token) -> None:
    _trace_id.reset(token)


def require() -> str:
    """取当前 traceId，取不到就补一个（并记 WARN）。

    与 Java `TraceId.generate()` 的用法一致：`traceId` 在几个落点上是 NOT NULL，
    宁可补一个对不上任何链路的随机值，也不要因为一个辅助字段丢掉整条记录。
    """
    value = current()
    if value:
        return value
    fallback = generate()
    logger.warning("当前上下文取不到 traceId（非请求线程？），已补一个随机值 %s", fallback)
    _trace_id.set(fallback)
    return fallback
