# -*- coding: utf-8 -*-
"""HTTP 状态码 / 业务码 断言矩阵（真机验证）。

**为什么要有这个**：这个项目的统一返回体把「HTTP 状态」和「业务码」分开表达，
所以一个接口"对不对"要看两个值。手敲 curl 逐个看，容易看漏，也不可复现。
这份脚本把每条契约写成一行 (名字, 期望 HTTP, 期望业务码, 调用)，
一次跑完并在**两个入口各跑一遍**：

  1. 直连后端 8081 —— 证明后端本身是对的
  2. 经 nginx :80 —— 证明反代没吃掉状态码（这一步单独有价值：
     nginx 配错 `proxy_intercept_errors` / `error_page` 时，状态码会被改成 200）

## 跑法

    # 先确保 kb-java 和 nginx 都在跑
    python tools/verify/http_matrix.py

    # 只打后端，不经过 nginx
    KB_SKIP_NGINX=1 python tools/verify/http_matrix.py

    # 换地址（比如临时把后端换到 9000）
    KB_BACKEND=http://127.0.0.1:9000 python tools/verify/http_matrix.py

## 什么时候它该失败

「未实现的接口 404/10004」这条现在由 `不存在的路径`（`/api/nonexistent-xyz`）钉住。
`/api/doc` 与 `/api/kb` 一样，`modules/doc` 落地后就不再是未实现，已改成正面断言 200/0
（见下方 CASES）。再有一个模块落地时，记得把它的那条也跟着改。
"""
import json
import os
import sys

# [gbk-guard] 控制台 GBK 下 decode('utf-8','replace') 可能产出 U+FFFD，print 会抛 UnicodeEncodeError 打断脚本；errors='replace' 让它变 ?，断言不受影响。
try:
    sys.stdout.reconfigure(errors="replace")
except Exception:  # noqa: BLE001
    pass
import urllib.error
import urllib.request

# 本机把 HTTP_PROXY 注入成 http://127.0.0.1:10774，打本机地址会走代理拿到假 502。
# 空 ProxyHandler 显式禁用代理 —— 少了这行，脚本会报一堆看不懂的连接错误。
_opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

BACKEND = os.environ.get("KB_BACKEND", "http://127.0.0.1:8081")
NGINX = os.environ.get("KB_NGINX", "http://127.0.0.1")
SKIP_NGINX = os.environ.get("KB_SKIP_NGINX") == "1"
ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("KB_ADMIN_PASS", "admin123456")
TRACE_ID = os.environ.get("KB_TRACE_ID", "verify0000000001")

TIMEOUT = 10


def call(url, method="GET", body=None, token=None, content_type="application/json"):
    """返回 (http_status, raw_text)。传输层失败返回 (None, 'TRANSPORT ERROR: ...')。"""
    data = None
    if body is not None:
        data = body if isinstance(body, bytes) else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method)
    if data is not None:
        req.add_header("Content-Type", content_type)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    req.add_header("X-Trace-Id", TRACE_ID)
    try:
        with _opener.open(req, timeout=TIMEOUT) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return None, "TRANSPORT ERROR: %r" % (e,)


def brief(raw, limit=160):
    try:
        obj = json.loads(raw)
        return "code=%s message=%s" % (obj.get("code"), obj.get("message"))
    except Exception:  # noqa: BLE001
        return raw[:limit].replace("\n", " ")


def login(base):
    status, raw = call(base + "/api/auth/login", "POST",
                       {"username": ADMIN_USER, "password": ADMIN_PASS})
    if status != 200:
        print("登录失败（%s）：%s" % (status, brief(raw)))
        print("→ 先确认后端在跑、库里种子用户还在（V3 迁移）、密码没被改过。")
        sys.exit(2)
    return json.loads(raw)["data"]["token"]


def build_cases(token):
    """(名字, 期望 HTTP, 期望业务码, 调用函数)

    ⚠️ 改这里的期望值之前，先想清楚是**契约变了**还是**代码坏了**。
    """
    return [
        # ---- Spring 自带状态码的 4xx：必须保留自己的状态，不能被兜底成 500 ----
        # 2026-10-11 用户截图那个 bug：以下几条当时全是 500/99999。
        ("已实现的 /api/doc 列表", 200, 0, lambda b: call(b + "/api/doc", token=token)),
        ("不存在的路径", 404, 10004, lambda b: call(b + "/api/nonexistent-xyz", token=token)),
        ("请求体不是合法 JSON", 400, 10001,
         lambda b: call(b + "/api/auth/login", "POST", b'{"username": "admin", ')),
        ("方法用错（GET 打登录）", 405, 10001,
         lambda b: call(b + "/api/auth/login", "GET")),
        ("Content-Type 不对", 415, 10001,
         lambda b: call(b + "/api/auth/login", "POST", "username=admin",
                        content_type="text/plain")),

        # ---- 反向对照：正常请求不能被上面那些新分支误伤 ----
        ("[对照] 正常登录", 200, 0,
         lambda b: call(b + "/api/auth/login", "POST",
                        {"username": ADMIN_USER, "password": ADMIN_PASS})),
        ("[对照] 当前登录人", 200, 0, lambda b: call(b + "/api/auth/me", token=token)),
        ("[对照] 未登录访问 /api/kb", 401, 10002, lambda b: call(b + "/api/kb")),
        # /api/kb 已经是真接口了（2026-10-12 落地），这里验的是"列表能正常返回"，
        # 不是"未实现返回 404"。权限与分页的正确性归 kb_crud.py 管。
        ("[对照] 已登录访问 /api/kb 列表", 200, 0, lambda b: call(b + "/api/kb", token=token)),
    ]


def main():
    bases = [("直连后端 %s" % BACKEND, BACKEND)]
    if not SKIP_NGINX:
        bases.append(("经 nginx %s" % NGINX, NGINX))

    token = login(BACKEND)
    print("[login] ok，token 长度 %d" % len(token))
    cases = build_cases(token)

    failed = 0
    for label, base in bases:
        print("\n===== %s =====" % label)
        for name, want_http, want_code, fn in cases:
            status, raw = fn(base)
            try:
                code = json.loads(raw).get("code")
            except Exception:  # noqa: BLE001
                code = None
            ok = (status == want_http and code == want_code)
            if not ok:
                failed += 1
            extra = "" if ok else brief(raw)
            print("%s %-22s got HTTP=%-5s code=%-7s | want HTTP=%-5s code=%-7s | %s"
                  % ("PASS" if ok else "FAIL", name, status, code, want_http, want_code, extra))

    print("\n%s（共 %d 条 × %d 个入口，失败 %d）"
          % ("ALL PASS" if failed == 0 else "HAS FAILURES", len(cases), len(bases), failed))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
