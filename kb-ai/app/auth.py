"""所有 AI 业务接口共用的服务身份校验。"""
from __future__ import annotations

import secrets
from fastapi import Depends, Request

from .config import Settings, get_settings
from .errors import unauthorized


def require_internal_token(request: Request, settings: Settings = Depends(get_settings)) -> None:
    """校验 `X-Internal-Token`。挂在路由的 `dependencies` 上，不进 handler 的参数表。

    【为什么用 `secrets.compare_digest` 而不是 `==`】
    字符串 `==` 按字节短路比较，比得越久说明前缀越对 —— 理论上可用于逐字节猜密钥。
    这个服务只监听 127.0.0.1、调用方只有 Java，实际上猜不出来；
    但"改一行就用对的东西"没有理由不用，免得日后有人把监听地址改成 0.0.0.0
    才发现校验方式是错的。

    【两边都 `encode()` 再比】
    `compare_digest` 对 `str` 只接受 ASCII；请求头里塞个中文进来会抛 `TypeError`
    → 变成 500 + 一条跟问题无关的异常栈。编成 bytes 后，任何内容都只是"不相等"。

    【不把收到的值写进日志】
    可能只是"少带了"（无害），也可能是有人拿着真密钥在试（那就更不该抄进日志）。
    日志里只记"失败了"，traceId 已经够定位是谁调的。
    """
    provided = request.headers.get(settings.internal_token_header) or ""
    if not provided or not secrets.compare_digest(
        provided.encode("utf-8"), settings.internal_token.encode("utf-8")
    ):
        raise unauthorized(
            f"缺少或错误的 {settings.internal_token_header} —— "
            "/ai 接口仅供可信服务调用，必须与 Java 侧 kb.internal.token 一致"
        )
