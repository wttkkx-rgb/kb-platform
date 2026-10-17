"""OpenAI 兼容流式接口的本地桩（**真 HTTP、真 SSE 字节**）。

【为什么放在 `tools/verify/lib/` 而不是 `kb-ai/tests/`】
单测（`kb-ai/tests/test_llm_openai.py`）与真机脚本（`llm_answer.py`）都要用它，
而"抄第二份"在这个项目里已经出过事（两份 SSE 解析器各自漂移）。
所以放在这里作为**唯一来源**：`kb-ai/tests/llm_stub.py` 只是一个 sys.path 薄壳。

【为什么不用 `httpx.MockTransport`】
它替换掉的正是我们最容易写错的那一层：**字节怎么切、帧怎么拼**。
`/ai/chat` 这条链上已经踩过一次同类教训（SSE 帧必须单行、必须以空行结束 ——
错了不报错，只表现成前端偶发不显示），所以这里宁可起一个真 socket 服务，
让被测代码走完整的 httpx 流式路径。

【为什么允许"自己拼字节"而不是只给一段文本】
有的用例需要**把一个事件劈成两次 TCP 写**（`data: {"choi` + `ces":...}\n\n`），
有的需要塞注释行 / `[DONE]` / 非 JSON 帧。给 `wire` 直接写字节，
每个用例都能精确构造它要的那条流，而不用去桩里加一堆开关。

单独跑（给真机脚本用）：
    python tools/verify/lib/llm_stub.py 8199
"""

from __future__ import annotations

import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any


def sse_bytes(*contents: str, done: bool = True) -> list[bytes]:
    """按 OpenAI 的形状拼一段流：每个增量一帧，末尾 `[DONE]`。"""
    frames = []
    for content in contents:
        frame = json.dumps({"choices": [{"delta": {"content": content}}]}, ensure_ascii=False)
        frames.append(f"data: {frame}\n\n".encode("utf-8"))
    if done:
        frames.append(b"data: [DONE]\n\n")
    return frames


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args: Any) -> None:  # 别把桩的访问日志混进测试输出
        return

    def do_POST(self) -> None:  # noqa: N802
        stub: "OpenAiStub" = self.server.stub  # type: ignore[attr-defined]
        length = int(self.headers.get("content-length") or 0)
        raw = self.rfile.read(length) if length else b""
        try:
            body = json.loads(raw.decode("utf-8"))
        except ValueError:
            body = {"__unparsed__": raw.decode("utf-8", "replace")}
        stub.seen.append(
            {
                "path": self.path,
                "headers": {key.lower(): value for key, value in self.headers.items()},
                "body": body,
            }
        )

        if stub.status != 200:
            self.send_response(stub.status)
            self.send_header("content-type", "application/json")
            self.send_header("content-length", str(len(stub.error_body)))
            self.end_headers()
            self.wfile.write(stub.error_body)
            return

        self.send_response(200)
        self.send_header("content-type", "text/event-stream; charset=utf-8")
        self.send_header("cache-control", "no-cache")
        # 没有 content-length，靠 connection: close 让客户端知道流结束了
        self.send_header("connection", "close")
        self.end_headers()
        self.close_connection = True

        for piece in stub.wire:
            if stub.delay:
                time.sleep(stub.delay)
            self.wfile.write(piece)
            self.wfile.flush()


class OpenAiStub:
    """一个可以随时改行为的上游。`base_url` 直接喂给 `X-Ai-Base-Url`。"""

    def __init__(self) -> None:
        self.status = 200
        self.error_body = b'{"error":{"message":"invalid api key"}}'
        self.wire: list[bytes] = sse_bytes("年假按工龄计算", "，满三年 10 天[1]。")
        self.delay = 0.0
        self.seen: list[dict[str, Any]] = []
        self._server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        self._server.daemon_threads = True
        self._server.stub = self  # type: ignore[attr-defined]
        self._thread: threading.Thread | None = None

    # ---- 生命周期 ----
    def start(self) -> "OpenAiStub":
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()
        if self._thread is not None:
            self._thread.join(timeout=2)

    # ---- 给用例用的视图 ----
    @property
    def base_url(self) -> str:
        host, port = self._server.server_address[:2]
        return f"http://{host}:{port}/v1"

    @property
    def last(self) -> dict[str, Any]:
        """最近一次请求（path / headers / body）。"""
        assert self.seen, "上游一次都没被调用"
        return self.seen[-1]

    def reset(self, *, status: int = 200, wire: list[bytes] | None = None) -> None:
        self.status = status
        self.wire = sse_bytes("年假按工龄计算", "，满三年 10 天[1]。") if wire is None else wire
        self.delay = 0.0
        self.seen.clear()


if __name__ == "__main__":  # 给真机脚本用：python tools/verify/lib/llm_stub.py [port]
    import sys

    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8199
    server = ThreadingHTTPServer(("127.0.0.1", port), _Handler)
    server.daemon_threads = True
    stub = OpenAiStub.__new__(OpenAiStub)  # 只借它的行为字段，不再新起一个 socket
    stub.status, stub.error_body, stub.delay = 200, b'{"error":{"message":"invalid api key"}}', 0.0
    stub.wire = sse_bytes(
        "员工每年享有", "五天年假，满三年后十天[1]。"
    )
    stub.seen = []
    server.stub = stub  # type: ignore[attr-defined]
    print(f"桩已就绪：http://127.0.0.1:{port}/v1  （Ctrl-C 结束）", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
