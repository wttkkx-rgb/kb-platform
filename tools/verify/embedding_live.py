#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：kb-ai 的 embedding（向量检索）接线。

前提：kb-ai 已带 embedding 配置起在 KB_AI_APP（默认 8123），Ollama 已起且有
`qwen3-embedding:4b`。本脚本**不起服务**（起服务与跑脚本须同一次工具调用，见 MEMORY 铁律 10）。

它验证几组事情

    A. 能力与模型
       1. /health 的 embedding.provider=openai 且 configured=true（如实暴露能力）
       2. Ollama 真的装了这个模型（/api/tags 里有）
    B. ingest 真向量化（真文件 → 真切片 → 向量落库）
       3. 处理一份真 md 文件，回调 READY
       4. 直接读 kb-ai 的 sqlite，断言这批切片的 `vector` 列**非 NULL**（不是 bm25-only 的半成品）
    C. 三种检索模式（直连 kb-ai，经真 Ollama 向量化）
       5. vector：命中且 vectorScore 非空、bm25Score 为 NULL
       6. hybrid：命中且 vectorScore 与 bm25Score 都非空（两条通道都参与）
       7. auto：仍能召回（能力齐了应落到 hybrid，机制级由单测钉住，这里只看"能召回"）
       8. ★ 权限反向：换一个 deptIds 用 vector 模式必须**查不到**
       9. ★ 空 kbIds 用 vector 模式 → 空结果（fail-closed，向量通道同样是这道闸门）

清场：收尾用 /ai/purge 删掉测试库的切片（要 KB_INTERNAL_TOKEN），/health 归零。

环境变量
    KB_AI_APP            kb-ai 地址，默认 http://127.0.0.1:8123
    KB_AI_DATA_DIR       kb-ai 实际用的数据目录（用来直接读 sqlite 断言向量真的落库了）
    KB_AI_INTERNAL_TOKEN / KB_INTERNAL_TOKEN    所有 /ai 接口要求的共享密钥
    OLLAMA_URL           Ollama 地址，默认 http://127.0.0.1:11434
    EMBED_MODEL          模型名，默认 qwen3-embedding:4b

依赖：kb-ai 已起（KB_AI_DATA_DIR 指一个**临时**目录，别指真库 —— 本脚本会写切片但收尾清掉）；
      本脚本不依赖 python-docx / pymupdf（只用 md）。
"""

from __future__ import annotations

import json
import os
import socket
import sqlite3
import sys

# [gbk-guard] 控制台 GBK 下 decode('utf-8','replace') 可能产出 U+FFFD，print 会抛 UnicodeEncodeError 打断脚本；errors='replace' 让它变 ?，断言不受影响。
try:
    sys.stdout.reconfigure(errors="replace")
except Exception:  # noqa: BLE001
    pass
import tempfile
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

# 【必须去掉代理】与其它验证脚本同一条理由：否则 127.0.0.1 请求被送去代理。
for _proxy_var in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
    os.environ.pop(_proxy_var, None)

KB_AI_APP = os.environ.get("KB_AI_APP", "http://127.0.0.1:8123").rstrip("/")
KB_AI_DATA_DIR = os.environ.get("KB_AI_DATA_DIR", "")
KB_INTERNAL_TOKEN = os.environ.get("KB_AI_INTERNAL_TOKEN") or os.environ.get("KB_INTERNAL_TOKEN", "")
OLLAMA_URL = os.environ.get("OLLAMA_URL", "http://127.0.0.1:11434").rstrip("/")
EMBED_MODEL = os.environ.get("EMBED_MODEL", "qwen3-embedding:4b")

_results: list[tuple[str, str, str]] = []


def check(name: str, ok: bool, detail: str = "") -> bool:
    _results.append(("PASS" if ok else "FAIL", name, detail))
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" —— {detail}" if detail else ""))
    return ok


def skip(name: str, why: str) -> None:
    _results.append(("SKIP", name, why))
    print(f"  [SKIP] {name} —— {why}")


def group(title: str) -> None:
    print(f"\n=== {title} ===")


def call(method: str, url: str, body=None, headers: dict | None = None, timeout: float = 120.0):
    data = None
    hdrs = dict(headers or {})
    if url.startswith(KB_AI_APP + "/ai/"):
        if not KB_INTERNAL_TOKEN:
            raise RuntimeError("Set KB_AI_INTERNAL_TOKEN or KB_INTERNAL_TOKEN before calling /ai interfaces")
        hdrs.setdefault("X-Internal-Token", KB_INTERNAL_TOKEN)
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json; charset=utf-8")
    request = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read().decode("utf-8", "replace")
            status = response.status
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", "replace")
        status = exc.code
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}"
    try:
        return status, json.loads(raw)
    except ValueError:
        return status, raw


def port_is_open(host: str, port: int) -> bool:
    with socket.socket() as sock:
        sock.settimeout(1.0)
        return sock.connect_ex((host, port)) == 0


# ------------------------------------------------------------------ 回调桩

class _CallbackHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args) -> None:
        return

    def do_POST(self) -> None:  # noqa: N802
        length = int(self.headers.get("content-length") or 0)
        raw = self.rfile.read(length) if length else b""
        self.server.payloads.append(json.loads(raw or b"{}"))
        body = json.dumps({"code": 0, "message": "ok",
                           "data": {"accepted": True, "applied": True, "reason": None},
                           "traceId": "x"}).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class CallbackStub:
    def __init__(self) -> None:
        self.payloads: list[dict] = []
        self._server = ThreadingHTTPServer(("127.0.0.1", 0), _CallbackHandler)
        self._server.daemon_threads = True
        self._server.payloads = self.payloads
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)

    @property
    def base_url(self) -> str:
        host, port = self._server.server_address[:2]
        return f"http://{host}:{port}"

    def start(self) -> "CallbackStub":
        self._thread.start()
        return self

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=2)


# ------------------------------------------------------------------ 各组

def run_a_group() -> None:
    group("A. 能力与模型")
    status, body = call("GET", f"{KB_AI_APP}/health")
    emb = (body or {}).get("embedding", {}) if isinstance(body, dict) else {}
    check("/health 的 embedding.provider=openai", emb.get("provider") == "openai", f"={emb}")
    check("/health 的 embedding.configured=true", emb.get("configured") is True, f"configured={emb.get('configured')}")
    check("库里有切片计数（首末两端都出现才算数）", isinstance(body, dict) and isinstance(body.get("store"), dict), "")

    status, body = call("GET", f"{OLLAMA_URL}/api/tags", timeout=10.0)
    names = [m.get("name") for m in (body or {}).get("models", [])] if isinstance(body, dict) else []
    check(f"Ollama 装了 {EMBED_MODEL}", EMBED_MODEL in names, f"models={names}")


def run_b_group(stub: CallbackStub) -> str | None:
    group("B. ingest 真向量化")
    if not KB_AI_DATA_DIR:
        skip("整个 B 组", "没设 KB_AI_DATA_DIR，无法直接读 sqlite 断言向量落库")
        return None

    # 一份能切出标题路径的 md（内容要够"跟某个问句相关"，供 C 组检索）
    with tempfile.TemporaryDirectory() as tmp:
        doc = Path(tmp) / "年假制度.md"
        doc.write_text(
            "# 年假制度\n\n员工每年享有五天年假。工作满三年后增加到十天。\n\n"
            "年假天数与工龄挂钩：满一年五天，满三年十天，满十年十五天。",
            encoding="utf-8",
        )

        doc_id = f"emb-{int(time.time())}"
        payload = {
            "docId": doc_id,
            "kbId": "5001",
            "docTitle": "年假制度",
            "deptId": "1001",
            "aclDeptIds": ["1001"],
            "fileUrl": doc.as_uri(),
            "fileType": "md",
            "chunkSize": 200,
            "chunkOverlap": 20,
            "indexVersion": 1,
            "callbackUrl": f"{stub.base_url}/internal/ai/callback/ingest",
            "traceId": "emb-live-1",
        }
        status, body = call("POST", f"{KB_AI_APP}/ai/ingest", payload, timeout=120.0)
        check("/ai/ingest 受理（accepted）", status == 200 and isinstance(body, dict) and body.get("accepted") is True,
              f"status={status} body={str(body)[:160]}")

        # 等回调（异步受理）：README 说首次上传十几秒，这里给足 60s
        deadline = time.time() + 60
        while time.time() < deadline and not stub.payloads:
            time.sleep(0.5)
        cb = stub.payloads[0] if stub.payloads else {}
        check("回调 READY（向量化在落库前完成，失败才会 FAILED）",
              cb.get("status") == "READY", f"callback={str(cb)[:160]}")

        # 直接读 sqlite，断言向量真的落库了（这是"不是 bm25-only 半成品"的硬证据）
        db_path = Path(KB_AI_DATA_DIR) / "kb.sqlite3"
        vectors_ok = False
        dtype = ""
        if db_path.exists():
            conn = sqlite3.connect(db_path)
            conn.row_factory = sqlite3.Row
            rows = conn.execute("SELECT vector FROM chunk WHERE doc_id = ?", (doc_id,)).fetchall()
            conn.close()
            vectors_ok = bool(rows) and all(row["vector"] is not None for row in rows)
            if rows and rows[0]["vector"] is not None:
                dim = len(rows[0]["vector"]) // 4
                dtype = f"rows={len(rows)} dim={dim}"
        check("切片落库且 vector 列非 NULL（真向量，不是占位）", vectors_ok, dtype)

        return doc_id


def run_c_group(doc_id: str | None) -> None:
    group("C. 三种检索模式（经真 Ollama 向量化）")
    if doc_id is None:
        skip("整个 C 组", "B 组被跳过，没有可检索的文档")
        return

    def retrieve(question, dept_ids, kb_ids, mode):
        return call(
            "POST", f"{KB_AI_APP}/ai/retrieve",
            {"question": question, "deptIds": dept_ids, "kbIds": kb_ids,
             "topK": 10, "retrievalMode": mode},
            timeout=120.0,
        )

    status, body = retrieve("年假有几天", ["1001"], ["5001"], "vector")
    segs = (body or {}).get("segments", []) if isinstance(body, dict) else []
    hit = next((s for s in segs if s.get("docId") == doc_id), None)
    check("vector：命中目标文档", status == 200 and hit is not None, f"status={status} n={len(segs)}")
    check("vector：vectorScore 非空、bm25Score 为 NULL（纯向量通道）",
          bool(hit) and hit.get("vectorScore") is not None and hit.get("bm25Score") is None,
          f"vectorScore={hit.get('vectorScore') if hit else None} bm25Score={hit.get('bm25Score') if hit else None}")

    status, body = retrieve("年假有几天", ["1001"], ["5001"], "hybrid")
    segs = (body or {}).get("segments", []) if isinstance(body, dict) else []
    hit = next((s for s in segs if s.get("docId") == doc_id), None)
    check("hybrid：命中目标文档", status == 200 and hit is not None, f"status={status} n={len(segs)}")
    check("hybrid：两条通道都参与（vectorScore 与 bm25Score 都非空）",
          bool(hit) and hit.get("vectorScore") is not None and hit.get("bm25Score") is not None,
          f"vectorScore={hit.get('vectorScore') if hit else None} bm25Score={hit.get('bm25Score') if hit else None}")

    status, body = retrieve("年假有几天", ["1001"], ["5001"], "auto")
    segs = (body or {}).get("segments", []) if isinstance(body, dict) else []
    check("auto：仍能召回（能力齐了落到 hybrid，机制级由单测钉住）",
          status == 200 and any(s.get("docId") == doc_id for s in segs),
          f"status={status} n={len(segs)}")

    # 权限反向 + fail-closed（向量通道同样受这两道闸门约束）
    status, body = retrieve("年假有几天", ["1002"], ["5001"], "vector")
    segs = (body or {}).get("segments", []) if isinstance(body, dict) else []
    check("★ 权限反向：换 deptIds 用 vector 模式查不到", status == 200 and not segs,
          f"status={status} n={len(segs)}")

    status, body = retrieve("年假有几天", ["1001"], [], "vector")
    segs = (body or {}).get("segments", []) if isinstance(body, dict) else []
    check("★ 空 kbIds 用 vector 模式 → 空结果（fail-closed）", status == 200 and not segs,
          f"status={status} n={len(segs)}")


def run_cleanup(doc_id: str | None) -> None:
    group("清场")
    if doc_id is None:
        skip("清场", "没有需要删的文档")
        return
    if not KB_INTERNAL_TOKEN:
        skip("清场", "没设 KB_INTERNAL_TOKEN，无法 /ai/purge")
        return
    status, body = call(
        "POST", f"{KB_AI_APP}/ai/purge",
        {"kbId": "5001", "docIds": [doc_id]},
        {"X-Internal-Token": KB_INTERNAL_TOKEN},
        timeout=60.0,
    )
    check("/ai/purge 清掉测试切片", status == 200 and isinstance(body, dict) and body.get("deletedChunks"),
          f"status={status} body={str(body)[:160]}")
    time.sleep(0.3)
    status, body = call("GET", f"{KB_AI_APP}/health")
    store = (body or {}).get("store", {}) if isinstance(body, dict) else {}
    check("收尾 /health 的 chunks 归零（没留脏数据）", store.get("chunks") == 0, f"store={store}")


def main() -> int:
    a_host, a_port = (KB_AI_APP.split("://")[1].split(":") + [None])[:2]
    a_port = int(a_port or 80)
    if not port_is_open(a_host, a_port):
        print(f"kb-ai 没在监听 {KB_AI_APP} —— 先带 embedding 配置把它起起来（同一次调用里跑脚本）。")
        return 2
    if not port_is_open("127.0.0.1", 11434):
        print("Ollama 没在监听 11434 —— 先起 Ollama。")
        return 2

    print(f"kb-ai={KB_AI_APP}  dataDir={KB_AI_DATA_DIR or '(未设置)'}  ollama={OLLAMA_URL}  model={EMBED_MODEL}\n")

    run_a_group()
    stub = CallbackStub().start()
    doc_id: str | None = None
    try:
        doc_id = run_b_group(stub)
        run_c_group(doc_id)
    finally:
        stub.stop()
    run_cleanup(doc_id)

    passed = sum(1 for s, _, _ in _results if s == "PASS")
    failed = sum(1 for s, _, _ in _results if s == "FAIL")
    skipped = sum(1 for s, _, _ in _results if s == "SKIP")
    print(f"\n通过 {passed} / 失败 {failed} / 跳过 {skipped}")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())