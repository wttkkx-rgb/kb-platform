#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：kb-ai（Python 侧）的检索、切片与回调。

它验证的四组事情

    A. 服务本身
       1. /health 200，且**如实暴露能力**：embedding 未接时 provider=one/none 且 configured=false
       2. /health 里带的 dataDir 与我们以为的是同一个（防"验了半天是另一个库"）
    B. ingest 全流程（真文件 → 真切片 → 真回调）
       3. POST /ai/ingest 立刻返回 accepted + taskId（异步受理）
       4. 真 md 文件解析并切分落库：/health 的切片数真的涨了
       5. 回调报文对得上契约：status=READY、chunkCount 等于落库切片数、
          indexVersion 原样带回、带 X-Internal-Token、traceId 透传
       6. 文件取不到 → FAILED + errorMessage，且**不带 chunkCount**
          （"不传"与"传 0"语义不同，见 Java 的 IngestCallbackReq）
    C. 检索（不经过 Java，直连 kb-ai）
       7. bm25 命中刚 ingest 的那一片
       8. ★ 权限反向：同一句问题，换一个 deptIds 必须**查不到**（这条才是"过滤真的存在"）
       9. 空 kbIds → 200 + 空列表（fail-closed，不是"不限库"）
      10. vector / hybrid 在没有 embedding 时 → 503（**不降级成 bm25**）
      11. retrievalMode=auto → 400（与 Java 的 ChatProxyServiceImpl 同一口径：不收 auto）
    D. 与真 Java 的契约（**Java 不可达就 SKIP，不算失败**）
      12. 同一份 #36 报文打到真后端 → HTTP 200 + code 0 + accepted=false/DOC_NOT_FOUND
          （用不存在的 docId，所以**一行都不会写库**；这条验的是"两边的字段名与
          请求头真的对得上"——对不上时 Java 会给 10001 或 401，而那种错不会自己暴露）
      13. 故意用错密钥 → 401（证明 D 组第 12 条不是"闸门坏了才通过"）

环境变量
    KB_AI_APP          kb-ai 地址，默认 http://127.0.0.1:8123
    KB_AI_DATA_DIR     kb-ai 实际用的数据目录（**只用来判断"验的是不是真库"**，见下）
    KB_BACKEND         真 Java 后端，默认 http://127.0.0.1:8081
    KB_INTERNAL_TOKEN  共享密钥，默认取 kb-java 的 application-dev.yml（开发默认值）
    KB_ALLOW_DIRTY=1   允许在"不像临时目录"的 dataDir 上跑 B/C 组（默认拒绝）
    KB_SKIP_JAVA=1     跳过 D 组

【为什么数据目录要由环境变量告知，而不是从 /health 读】
`/health` 是无鉴权端点，"这个实例在用哪个库"属于内部信息，不该往上放
（所以服务只把它打在启动日志里）。而 B 组会把测试切片写进那个库、**kb-ai 没有删除接口**，
所以脚本必须能确认它不是真库 —— 于是改成由人显式传进来。不传就跳过 B/C，不猜。

依赖：kb-ai 已起（KB_AI_DATA_DIR 指一个临时目录）；
      B 组的 docx/pdf 两个用例要 python-docx / pymupdf，缺了就单独 SKIP。
      D 组要真 Java 后端在跑。
"""

from __future__ import annotations

import json
import os
import shutil
import socket
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

# 【必须去掉代理】本机注入了 HTTP_PROXY=http://127.0.0.1:10774，
# 而 urllib 默认会读它：打 127.0.0.1 的请求被送去代理，返回 502，
# 看起来像"服务没起"。所有验证脚本都要先做这一步。
for _proxy_var in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
    os.environ.pop(_proxy_var, None)

KB_AI_APP = os.environ.get("KB_AI_APP", "http://127.0.0.1:8123").rstrip("/")
KB_BACKEND = os.environ.get("KB_BACKEND", "http://127.0.0.1:8081").rstrip("/")
KB_SKIP_JAVA = os.environ.get("KB_SKIP_JAVA") == "1"
KB_ALLOW_DIRTY = os.environ.get("KB_ALLOW_DIRTY") == "1"

REPO = Path(__file__).resolve().parents[2]

_results: list[tuple[str, str, str]] = []


# ------------------------------------------------------------------ 输出

def check(name: str, ok: bool, detail: str = "") -> bool:
    _results.append(("PASS" if ok else "FAIL", name, detail))
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" —— {detail}" if detail else ""))
    return ok


def skip(name: str, why: str) -> None:
    _results.append(("SKIP", name, why))
    print(f"  [SKIP] {name} —— {why}")


def group(title: str) -> None:
    print(f"\n=== {title} ===")


# ------------------------------------------------------------------ HTTP

def call(method: str, url: str, body=None, headers: dict | None = None, timeout: float = 30.0):
    """返回 (状态码, 解析后的 body 或原始文本)。4xx/5xx 也照常返回，不抛。"""
    data = None
    hdrs = dict(headers or {})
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
    except Exception as exc:  # 连不上
        return 0, f"{type(exc).__name__}: {exc}"
    try:
        return status, json.loads(raw)
    except ValueError:
        return status, raw


def port_is_open(host: str, port: int) -> bool:
    with socket.socket() as sock:
        sock.settimeout(1.0)
        return sock.connect_ex((host, port)) == 0


# ------------------------------------------------------------------ 桩 Java（收回调）

class StubJava:
    def __init__(self) -> None:
        self.requests: list[dict] = []
        self._lock = threading.Lock()

    def record(self, item: dict) -> None:
        with self._lock:
            self.requests.append(item)

    def wait_for(self, count: int = 1, timeout: float = 15.0) -> bool:
        deadline = time.time() + timeout
        while time.time() < deadline:
            with self._lock:
                if len(self.requests) >= count:
                    return True
            time.sleep(0.2)
        return False


def start_stub() -> tuple[StubJava, ThreadingHTTPServer]:
    stub = StubJava()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(length) if length else b""
            stub.record(
                {
                    "path": self.path,
                    "token": self.headers.get("X-Internal-Token"),
                    "trace": self.headers.get("X-Trace-Id"),
                    "payload": json.loads(raw or b"{}"),
                }
            )
            body = json.dumps(
                {"code": 0, "message": "ok", "data": {"accepted": True, "applied": True, "reason": None}},
                ensure_ascii=False,
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args) -> None:
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    stub.port = server.server_address[1]
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return stub, server


# ------------------------------------------------------------------ 测试文件

def write_fixtures(directory: Path) -> dict[str, Path]:
    files: dict[str, Path] = {}
    md = directory / "年假制度.md"
    md.write_text(
        "# 年假制度\n\n"
        "员工每年享有五天年假，工作满三年后增加到十天。\n\n"
        "## 折算规则\n\n"
        "离职时按当年已工作月份折算，不足一天的部分不计。\n",
        encoding="utf-8",
    )
    files["md"] = md

    try:
        import docx  # noqa: F401

        document = docx.Document()
        document.add_heading("差旅报销制度", level=1)
        document.add_paragraph("出差前需要在系统里提交行程单，由直属主管审批。")
        document.add_paragraph("住宿标准为每晚上限四百元，超出部分自理。")
        docx_path = directory / "差旅报销制度.docx"
        document.save(str(docx_path))
        files["docx"] = docx_path
    except Exception as exc:  # 库不在就跳过这一个用例
        print(f"  （docx 夹具生成失败，该用例将 SKIP：{type(exc).__name__}）")

    try:
        import pymupdf

        pdf = pymupdf.open()
        page = pdf.new_page()
        page.insert_text((72, 96), "Annual leave policy", fontsize=14)
        page.insert_text((72, 130), "Employees get five days of paid leave per year.", fontsize=11)
        pdf_path = directory / "leave_policy.pdf"
        pdf.save(str(pdf_path))
        pdf.close()
        files["pdf"] = pdf_path
    except Exception as exc:
        print(f"  （pdf 夹具生成失败，该用例将 SKIP：{type(exc).__name__}）")

    missing = directory / "not-here.md"
    files["missing"] = missing  # 故意不创建
    return files


# ------------------------------------------------------------------ 主流程

def main() -> int:
    print(f"kb-ai      = {KB_AI_APP}")
    print(f"真 Java     = {KB_BACKEND}{'（KB_SKIP_JAVA=1，跳过 D 组）' if KB_SKIP_JAVA else ''}")

    host = urlparse(KB_AI_APP).hostname or "127.0.0.1"
    port = urlparse(KB_AI_APP).port or 80
    if not port_is_open(host, port):
        print(f"\nkb-ai 没在监听 {host}:{port} —— 先把服务起起来。这一层不 SKIP，因为它就是被测对象。")
        return 2

    health_status, health = call("GET", f"{KB_AI_APP}/health")
    data_dir = os.environ.get("KB_AI_DATA_DIR", "")
    scratch = bool(data_dir) and (
        "live" in Path(data_dir).name.lower() or "scratch" in data_dir.lower() or "temp" in data_dir.lower()
    )

    stub, server = start_stub()
    workspace = Path(tempfile.mkdtemp(prefix="kbai-live-"))
    fixtures = write_fixtures(workspace)

    try:
        # ---------------------------------------------------------- A
        group("A. 服务本身")
        check("GET /health 返回 200", health_status == 200, f"status={health_status}")
        if isinstance(health, dict):
            embedding = health.get("embedding") or {}
            check(
                "health 如实暴露 embedding 能力（未接时 configured=false）",
                embedding.get("configured") is False and embedding.get("provider") == "none",
                f"provider={embedding.get('provider')} configured={embedding.get('configured')}",
            )
            print(f"         store={health.get('store')} bm25TokenCache={health.get('bm25TokenCache')}")
            print(f"         KB_AI_DATA_DIR={data_dir or '（未提供）'}")
        else:
            check("health 是 JSON", False, str(health)[:200])

        if not (scratch or KB_ALLOW_DIRTY):
            group("B/C. ingest 与检索")
            skip(
                "整个 B/C 组",
                f"没能确认验的是临时库（KB_AI_DATA_DIR={data_dir or '未提供'}）。"
                "B 组会把测试切片写进那个库且 **kb-ai 没有删除接口**，所以默认拒绝。"
                "要用它就把 kb-ai 起在一个临时目录上，并把这个目录通过 KB_AI_DATA_DIR 告诉本脚本；"
                "或显式 KB_ALLOW_DIRTY=1，表示「我知道，写完我自己清」。",
            )
        else:
            run_b_and_c(stub, fixtures, health or {})

        # ---------------------------------------------------------- D
        group("D. 与真 Java 的契约（#36 回调）")
        run_java_group(stub)
    finally:
        server.shutdown()
        server.server_close()
        # 夹具目录必须自己收掉：每次跑都 mkdtemp 一个，不收就一直在临时目录里堆着。
        shutil.rmtree(workspace, ignore_errors=True)

    print("\n=== 汇总 ===")
    passed = sum(1 for status, _, _ in _results if status == "PASS")
    failed = sum(1 for status, _, _ in _results if status == "FAIL")
    skipped = sum(1 for status, _, _ in _results if status == "SKIP")
    print(f"通过 {passed} / 失败 {failed} / 跳过 {skipped}")
    for status, name, detail in _results:
        if status == "FAIL":
            print(f"  FAIL  {name} —— {detail}")
    return 1 if failed else 0


def run_b_and_c(stub: StubJava, fixtures: dict[str, Path], health: dict) -> None:
    # ---------------------------------------------------------- B
    group("B. ingest 全流程（真文件 → 真切片 → 真回调）")
    before = (health.get("store") or {}).get("chunks")
    doc_id = "900100000000000001"
    trace = "live-ingest-trace"
    payload = {
        "docId": doc_id,
        "kbId": "5001",
        "docTitle": "年假制度",
        "deptId": "1001",
        "aclDeptIds": ["1001"],
        "fileUrl": fixtures["md"].as_uri(),
        "fileType": "md",
        "chunkSize": 200,
        "chunkOverlap": 20,
        "indexVersion": 1,
        "callbackUrl": f"http://127.0.0.1:{stub_requests_port(stub)}/internal/ai/callback/ingest",
    }

    status, body = call("POST", f"{KB_AI_APP}/ai/ingest", payload, {"X-Trace-Id": trace})
    check("POST /ai/ingest 立刻返回 200 + accepted/taskId（异步受理）",
          status == 200 and isinstance(body, dict) and body.get("accepted") is True and body.get("taskId"),
          f"status={status} body={body}")

    received = stub.wait_for(1)
    check("处理完成后回调了 Java（桩服务收到 POST）", received,
          "" if received else "15 秒内没收到回调 —— 文档会永远停在 PARSING")
    if received:
        item = stub.requests[0]
        reported = item["payload"]
        check("回调路径是 /internal/ai/callback/ingest", item["path"] == "/internal/ai/callback/ingest", item["path"])
        check("回调带了 X-Internal-Token（否则 Java 侧 401）", bool(item["token"]), f"len={len(item['token'] or '')}")
        check("traceId 透传到回调", item["trace"] == trace, f"收到 {item['trace']!r}")
        check("回调 status=READY", reported.get("status") == "READY", str(reported.get("status")))
        check("回调 docId/indexVersion 原样带回",
              reported.get("docId") == doc_id and reported.get("indexVersion") == 1, str(reported))

        health2 = call("GET", f"{KB_AI_APP}/health")[1] or {}
        after = (health2.get("store") or {}).get("chunks")
        check("切片真的落库了（/health 的 chunks 计数增长）",
              isinstance(after, int) and isinstance(before, int) and after > before,
              f"{before} → {after}")
        check("回调的 chunkCount 等于落库增量",
              reported.get("chunkCount") is not None and reported.get("chunkCount") == (after - before),
              f"chunkCount={reported.get('chunkCount')} 增量={None if not isinstance(after, int) else after - before}")

    # 失败路径
    stub2_requests_before = len(stub.requests)
    fail_payload = dict(payload, docId="900100000000000002", fileUrl=str(fixtures["missing"]))
    status, body = call("POST", f"{KB_AI_APP}/ai/ingest", fail_payload)
    check("文件不存在时仍受理（200 + accepted）", status == 200 and (body or {}).get("accepted") is True,
          f"status={status} body={body}")
    got = stub.wait_for(stub2_requests_before + 1)
    if check("失败也要回调（否则文档永远 PARSING）", got, "" if got else "没收到第二条回调"):
        reported = stub.requests[-1]["payload"]
        check("失败回调 status=FAILED 且带 errorMessage",
              reported.get("status") == "FAILED" and bool(reported.get("errorMessage")),
              f"status={reported.get('status')} errorMessage={str(reported.get('errorMessage'))[:80]}")
        check("失败回调**不带** chunkCount（不传 ≠ 传 0）",
              "chunkCount" not in reported, str(reported))

    for kind, file_type in (("docx", "docx"), ("pdf", "pdf")):
        if kind not in fixtures:
            skip(f"{file_type} 解析", f"夹具没能生成（缺 {kind} 依赖）")
            continue
        item_payload = dict(
            payload,
            docId=f"9001000000000000{10 + len(kind)}",
            fileUrl=fixtures[kind].as_uri(),
            fileType=file_type,
            docTitle=kind,
        )
        status, body = call("POST", f"{KB_AI_APP}/ai/ingest", item_payload)
        mark = len(stub.requests)
        ok = stub.wait_for(mark + 1)
        reported = stub.requests[-1]["payload"] if ok else {}
        check(f"{file_type} 真的解析出正文并被回调 READY",
              ok and reported.get("status") == "READY" and (reported.get("chunkCount") or 0) > 0,
              f"status={reported.get('status')} chunkCount={reported.get('chunkCount')} "
              f"errorMessage={str(reported.get('errorMessage'))[:60]}")

    # ---------------------------------------------------------- C
    group("C. 检索（直连 kb-ai，不经过 Java）")
    query = "年假有几天"
    status, body = call("POST", f"{KB_AI_APP}/ai/retrieve", {
        "question": query, "deptIds": ["1001"], "kbIds": ["5001"], "topK": 5, "retrievalMode": "bm25",
    })
    segments = (body or {}).get("segments") if isinstance(body, dict) else None
    check("bm25 召回刚 ingest 的那一片", status == 200 and bool(segments),
          f"status={status} segments={len(segments or [])}")
    if segments:
        first = segments[0]
        check("片段字段齐全（segmentId/docId/content/score）",
              first.get("segmentId") and first.get("docId") and first.get("content") and first.get("score") is not None,
              str({k: first.get(k) for k in ("segmentId", "docId", "score", "bm25Score")}))
        check("segmentId 是确定性的 docId-版本-序号",
              str(first.get("segmentId", "")).startswith(f"{doc_id}-1-"), str(first.get("segmentId")))
        check("vectorScore/rerankScore 是 null 而不是 0（没算 ≠ 算了得 0 分）",
              first.get("vectorScore") is None and first.get("rerankScore") is None,
              f"vectorScore={first.get('vectorScore')} rerankScore={first.get('rerankScore')}")

    # ★ 权限反向
    status, body = call("POST", f"{KB_AI_APP}/ai/retrieve", {
        "question": query, "deptIds": ["1002"], "kbIds": ["5001"], "topK": 5, "retrievalMode": "bm25",
    })
    other = (body or {}).get("segments") if isinstance(body, dict) else None
    check("★ 换个部门查不到同一个问题（权限过滤真的存在）", status == 200 and other == [],
          f"status={status} segments={other if other != [] else '空'}")

    status, body = call("POST", f"{KB_AI_APP}/ai/retrieve", {
        "question": query, "deptIds": ["1001"], "kbIds": [], "topK": 5, "retrievalMode": "bm25",
    })
    check("空 kbIds → 200 + 空列表（fail-closed，不是不限库）",
          status == 200 and (body or {}).get("segments") == [], f"status={status} body={body}")

    for mode in ("vector", "hybrid"):
        status, body = call("POST", f"{KB_AI_APP}/ai/retrieve", {
            "question": query, "deptIds": ["1001"], "kbIds": ["5001"], "retrievalMode": mode,
        })
        check(f"retrievalMode={mode} 没有 embedding 时 → 503（不降级成 bm25）",
              status == 503 and isinstance(body, dict) and body.get("error") == "embedding_not_configured",
              f"status={status} error={(body or {}).get('error') if isinstance(body, dict) else body}")

    status, body = call("POST", f"{KB_AI_APP}/ai/retrieve", {
        "question": query, "deptIds": ["1001"], "kbIds": ["5001"], "retrievalMode": "auto",
    })
    check("retrievalMode=auto → 400（与 Java 侧同一口径：不收 auto）",
          status == 400, f"status={status} body={body}")

    status, body = call("POST", f"{KB_AI_APP}/ai/retrieve", {
        "question": query, "deptIds": [], "kbIds": ["5001"], "retrievalMode": "bm25",
    })
    check("空 deptIds → 400（它是权限过滤的唯一依据，没有安全解释）", status == 400,
          f"status={status} body={body}")


def stub_requests_port(stub: StubJava) -> int:
    """桩服务监听的端口（`start_stub` 时记在实例上）。"""
    return int(stub.port)  # type: ignore[attr-defined]


def run_java_group(stub: StubJava) -> None:
    if KB_SKIP_JAVA:
        skip("整个 D 组", "KB_SKIP_JAVA=1")
        return
    parsed = urlparse(KB_BACKEND)
    if not port_is_open(parsed.hostname or "127.0.0.1", parsed.port or 80):
        skip("整个 D 组", f"真 Java 后端没在监听 {KB_BACKEND}（先起后端再跑这组）")
        return

    token = os.environ.get("KB_INTERNAL_TOKEN") or default_internal_token()
    if not token:
        skip("整个 D 组", "拿不到共享密钥：设 KB_INTERNAL_TOKEN，或确认 kb-java/src/main/resources/application-dev.yml 里有 kb.internal.token")
        return

    url = f"{KB_BACKEND}/internal/ai/callback/ingest"
    payload = {"docId": "999999999999999999", "status": "READY", "chunkCount": 3,
               "indexVersion": 1, "errorMessage": None, "costMs": 12}
    status, body = call("POST", url, payload, {"X-Internal-Token": token},
                        timeout=10.0)
    check("带正确密钥打真 Java → HTTP 200 + code 0",
          status == 200 and isinstance(body, dict) and body.get("code") == 0,
          f"status={status} body={str(body)[:200]}")
    if isinstance(body, dict) and body.get("code") == 0:
        data = body.get("data") or {}
        check("字段名对得上（Java 认出了 docId/status/indexVersion，给了真实业务结论而不是 10001）",
              data.get("reason") == "DOC_NOT_FOUND" and data.get("accepted") is False,
              f"data={data}")
        print("         说明：用不存在的 docId，Java 只 selectById 后返回，**一行都没写库**")

    status, body = call("POST", url, payload, {"X-Internal-Token": "x" * 40}, timeout=10.0)
    check("用错密钥 → 401（证明上一条不是闸门坏了才通过）", status == 401,
          f"status={status} body={str(body)[:120]}")


def default_internal_token() -> str | None:
    """从 application-dev.yml 读共享密钥（那是公开的开发默认值，不是真实凭据）。"""
    cfg = REPO / "kb-java" / "src" / "main" / "resources" / "application-dev.yml"
    if not cfg.exists():
        return None
    inside = False
    for line in cfg.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped.startswith("#"):
            continue
        if stripped.startswith("internal:"):
            inside = True
            continue
        if inside:
            if stripped.startswith("token:"):
                return stripped.split(":", 1)[1].strip().strip('"').strip("'")
            if stripped and not line.startswith((" ", "\t")):
                inside = False
    return None


if __name__ == "__main__":
    sys.exit(main())
