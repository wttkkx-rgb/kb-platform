"""OpenAI 兼容 `/v1/embeddings` 的本地桩（**真 HTTP、真 JSON**）。

【为什么单独一个桩，不塞进 `tools/verify/lib/llm_stub.py`】
那个桩服务的是**流式 chat completions**（返回 SSE 字节），embedding 端点是
一次性 JSON 响应 —— 混在一起会让一个文件同时负担两套帧格式。而 embedding
的**真机验收直接用真 Ollama**，不需要独立进程桩，所以这个桩只服务单测，
放在 `kb-ai/tests/` 即可（见文件头那条"单测与真机共用一份"的取舍在此不适用）。

【向量怎么给】
默认给**确定性的归一化 8 维向量**：同一个文本始终得到同一个向量（cos 1），
这样余弦测试可以精确断言顺序，不依赖"某个哈希碰巧散开"。
`vector_fn` 可被用例替换成任意行为（比如全零、维度错、条数不对）。
"""

from __future__ import annotations

import hashlib
import math
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Callable

#: 默认向量维度。
DIM = 8


def _unit_vector(text: str) -> list[float]:
    """文本 → 归一化的确定性 8 维向量（[-1,1] 内）。"""
    out: list[float] = []
    for i in range(DIM):
        digest = hashlib.md5(f"{text}#{i}".encode("utf-8")).digest()
        out.append((digest[0] / 255.0) * 2.0 - 1.0)
    norm = math.sqrt(sum(v * v for v in out)) or 1.0
    return [v / norm for v in out]


class _Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args: Any) -> None:  # 桩的访问日志别混进测试输出
        return

    def do_POST(self) -> None:  # noqa: N802
        stub: "EmbeddingsStub" = self.server.stub  # type: ignore[attr-defined]
        length = int(self.headers.get("content-length") or 0)
        raw = self.rfile.read(length) if length else b""
        try:
            import json

            body = json.loads(raw.decode("utf-8"))
        except Exception:
            body = {"__unparsed__": raw.decode("utf-8", "replace")}
        stub.seen.append(
            {
                "path": self.path,
                "headers": {key.lower(): value for key, value in self.headers.items()},
                "body": body,
            }
        )

        if stub.status != 200:
            body_bytes = stub.error_body
            self.send_response(stub.status)
            self.send_header("content-type", "application/json")
            self.send_header("content-length", str(len(body_bytes)))
            self.end_headers()
            self.wfile.write(body_bytes)
            return

        import json

        payload = json.dumps(stub.respond(body), ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


class EmbeddingsStub:
    """一个可随时改行为的上游。`base_url` 直接喂给 `KB_AI_EMBEDDING_BASE_URL`。"""

    def __init__(self, vector_fn: Callable[[str], list[float]] | None = None) -> None:
        self.status = 200
        self.error_body = b'{"error":{"message":"invalid api key"}}'
        self.vector_fn = vector_fn or _unit_vector
        self.seen: list[dict[str, Any]] = []
        self._server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        self._server.daemon_threads = True
        self._server.stub = self  # type: ignore[attr-defined]
        self._thread: threading.Thread | None = None

    # ---- 生命周期 ----
    def start(self) -> "EmbeddingsStub":
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()
        if self._thread is not None:
            self._thread.join(timeout=2)

    @property
    def base_url(self) -> str:
        host, port = self._server.server_address[:2]
        return f"http://{host}:{port}/v1"

    @property
    def last(self) -> dict[str, Any]:
        assert self.seen, "上游一次都没被调用"
        return self.seen[-1]

    def respond(self, body: Any) -> dict[str, Any]:
        """按请求体里的 `input` 生成 OpenAI 兼容响应。"""
        inputs = body.get("input") if isinstance(body, dict) else []
        if isinstance(inputs, str):
            inputs = [inputs]
        data = [
            {
                "object": "embedding",
                "index": index,
                "embedding": self.vector_fn(text),
            }
            for index, text in enumerate(inputs)
        ]
        return {
            "object": "list",
            "data": data,
            "model": body.get("model") if isinstance(body, dict) else None,
            "usage": {"prompt_tokens": 0, "total_tokens": 0},
        }

    def reset(self, *, status: int = 200, vector_fn: Callable[[str], list[float]] | None = None) -> None:
        self.status = status
        self.vector_fn = vector_fn or _unit_vector
        self.seen.clear()