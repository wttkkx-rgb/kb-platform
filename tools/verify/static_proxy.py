# -*- coding: utf-8 -*-
"""本地静态站 + `/api` 反代 —— 用来做**反向回退验证**。

## 为什么需要它

「测试全绿」不等于「测到了东西」。要证明断言不是空转，就得让它**能变红**：
把源码还原成修复前的版本、另建一份旧产物，用**同一个脚本**再跑一遍，看它如期失败。

纯 `python -m http.server` 做不到这件事，因为：

1. 它没有 SPA 兜底 —— 前端是 history 路由，`/kb` 这类子路径会直接 404，
   页面根本没加载，断言会因为**错误的原因**变红，等于白测。（等价于 nginx 的 try_files）
2. 它没有 `/api` 反代 —— 页面拿不到后端响应，红字会变成"网络错误"，
   证明不了任何关于文案/状态码的改动。

所以这里手写一个约 100 行的：剥掉 `/api` 前缀转发到后端 + SPA 回退到 index.html。

## 跑法

    # 1) 假设旧产物已经建好：cd kb-web && npx vite build --outDir dist-old --emptyOutDir
    # 2) 起这个服务
    python tools/verify/static_proxy.py --root kb-web/dist-old --port 18081

    # 3) 让 ui_check.cjs 指向它
    KB_APP=http://127.0.0.1:18081/ KB_CDP_PORT=9334 KB_TAG=old \
      node tools/verify/ui_check.cjs

    # 4) 收尾：停掉服务，确认端口释放（别让它占着端口挡了自己起后端）

## 两个坑

- **环境代理**：本机 `HTTP_PROXY` 被注入成 `127.0.0.1:10774`，不显式禁用就会
  走代理、拿到 502，看起来像"后端挂了"。
- **入口要用根路径 `/`**，不要给 `/index.html`：vue-router 不匹配
  `/index.html` 这个 pathname，页面会是空白或 NotFound，登录表单根本不存在。
"""
import argparse
import http.server
import os
import socketserver
import sys

# [gbk-guard] 控制台 GBK 下 decode('utf-8','replace') 可能产出 U+FFFD，print 会抛 UnicodeEncodeError 打断脚本；errors='replace' 让它变 ?，断言不受影响。
try:
    sys.stdout.reconfigure(errors="replace")
except Exception:  # noqa: BLE001
    pass
import urllib.error
import urllib.parse
import urllib.request

# 显式禁用环境代理 —— 否则打不通本机后端
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

MIME = {
    ".html": "text/html; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".mjs": "text/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".ico": "image/x-icon",
    ".woff2": "font/woff2",
}

HOP_BY_HOP = {"connection", "transfer-encoding", "content-length", "keep-alive",
              "proxy-authenticate", "proxy-authorization", "te", "trailer", "upgrade"}


def make_handler(root: str, backend: str):
    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            print("[static] " + (fmt % args), flush=True)

        def _send(self, status, body: bytes, ctype="text/plain; charset=utf-8"):
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def _proxy(self):
            body = None
            length = self.headers.get("Content-Length")
            if length:
                body = self.rfile.read(int(length))
            # self.path 已经带 query，直接拼到后端地址上
            req = urllib.request.Request(backend + self.path, data=body, method=self.command)
            for k, v in self.headers.items():
                if k.lower() in HOP_BY_HOP or k.lower() == "host":
                    continue
                req.add_header(k, v)
            try:
                with OPENER.open(req, timeout=30) as resp:
                    raw = resp.read()
                    self.send_response(resp.status)
                    for k, v in resp.headers.items():
                        if k.lower() in HOP_BY_HOP:
                            continue
                        self.send_header(k, v)
                    self.send_header("Content-Length", str(len(raw)))
                    self.end_headers()
                    self.wfile.write(raw)
            except urllib.error.HTTPError as e:
                # 4xx/5xx 也要原样透传状态码和 body —— 这正是我们要观察的东西
                raw = e.read()
                self.send_response(e.code)
                for k, v in e.headers.items():
                    if k.lower() in HOP_BY_HOP:
                        continue
                    self.send_header(k, v)
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        def _static(self):
            rel = urllib.parse.urlsplit(self.path).path.lstrip("/") or "index.html"
            full = os.path.join(root, rel.replace("/", os.sep))
            if not os.path.isfile(full):
                full = os.path.join(root, "index.html")  # SPA 兜底
            if not os.path.isfile(full):
                self._send(404, b"index.html not found in root")
                return
            with open(full, "rb") as f:
                data = f.read()
            ext = os.path.splitext(full)[1].lower()
            self._send(200, data, MIME.get(ext, "application/octet-stream"))

        def _route(self):
            if urllib.parse.urlsplit(self.path).path.startswith("/api/"):
                self._proxy()
            else:
                self._static()

        do_GET = _route
        do_POST = _route
        do_PUT = _route
        do_PATCH = _route
        do_DELETE = _route
        do_HEAD = _route
        do_OPTIONS = _route

    return Handler


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    ap = argparse.ArgumentParser(description="静态站 + /api 反代（反向回退验证用）")
    ap.add_argument("--root", required=True, help="静态文件根目录，例如 kb-web/dist-old")
    ap.add_argument("--port", type=int, default=18081, help="监听端口（默认 18081，冷门端口）")
    ap.add_argument("--backend", default="http://127.0.0.1:8081", help="后端地址")
    args = ap.parse_args()

    root = os.path.abspath(args.root)
    if not os.path.isfile(os.path.join(root, "index.html")):
        print("警告：%s 下没有 index.html，可能是构建产物没建出来。" % root)
        return 2

    print("serving %s\n  on http://127.0.0.1:%d   (proxy /api -> %s)"
          % (root, args.port, args.backend), flush=True)
    print("Ctrl+C 停止。收尾记得确认端口已释放。", flush=True)
    try:
        Server(("127.0.0.1", args.port), make_handler(root, args.backend)).serve_forever()
    except KeyboardInterrupt:
        print("\nstopped")
    return 0


if __name__ == "__main__":
    sys.exit(main())
