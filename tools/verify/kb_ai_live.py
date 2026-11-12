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
    E. SSE 问答（`/ai/chat` 的真事件流，直连 kb-ai，不经过 Java）
      14. ★ 拒答路径**不需要模型**：空 kbIds（fail-closed）→ 200 + 结构完整的事件流，
          事件序列逐项对上 §3.6.5，`done.rejected=true` 且 `code=40003`
      15. 帧的**字节层面**三条：帧以空行结束、每帧只有一行 `data:`、中文原样发出
          （不是 `\\uXXXX`）。这三条错了都不会报错，只会"前端偶发不显示"
      16. 响应头就是 SSE 该有的：`text/event-stream` + `X-Accel-Buffering: no` + `no-transform`
      17. ★ 有召回但本服务没有模型 → **503**（而不是"200 然后流里说失败"）。
          这条与 E 组第 14 条是一对：**能拒答、不能生成**，两种结果分别在状态码与事件流上体现
      18. ★ 权限反向：同一句问题换一个 deptIds → 拒答（证明 chat 里的权限过滤
          与检索接口一致 —— 否则聊天接口会绕开部门边界把别部门的切片喂给模型）
      19. ★ 带齐 `X-Ai-*` 三个头 → 503 的说法从"没凭据"变成"缺 LLM 实现类"，
          且响应体里**不含明文 Key**（打码在 HTTP 边界上也成立，不只是单测里那个 `__repr__`）

环境变量
    KB_AI_APP          kb-ai 地址，默认 http://127.0.0.1:8123
    KB_AI_DATA_DIR     kb-ai 实际用的数据目录（**只用来判断"验的是不是真库"**，见下）
    KB_BACKEND         真 Java 后端，默认 http://127.0.0.1:8081
    KB_AI_INTERNAL_TOKEN / KB_INTERNAL_TOKEN  所有 /ai 接口的共享密钥，默认取 kb-java 的 application-dev.yml（开发默认值）
    KB_ALLOW_DIRTY=1   允许在"不像临时目录"的 dataDir 上跑 B/C 组（默认拒绝）
    KB_SKIP_JAVA=1     跳过 D 组

E 组里第 14~16 条**不依赖库里有没有切片**（空 kbIds 就是拒答路径），所以
B/C 被跳过时它们照跑；第 17~19 条要先"有召回"，没跑 B/C 就 SKIP 并说明原因。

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


def ai_headers(url: str, headers: dict | None = None) -> dict:
    """Send the service token only to this script's configured AI business endpoint."""
    result = dict(headers or {})
    if url.startswith(KB_AI_APP + "/ai/"):
        token = (os.environ.get("KB_AI_INTERNAL_TOKEN") or os.environ.get("KB_INTERNAL_TOKEN")
                 or default_internal_token())
        if not token:
            raise RuntimeError("Set KB_AI_INTERNAL_TOKEN or KB_INTERNAL_TOKEN before calling /ai interfaces")
        result.setdefault("X-Internal-Token", token)
    return result


# ------------------------------------------------------------------ HTTP

def call(method: str, url: str, body=None, headers: dict | None = None, timeout: float = 30.0):
    """返回 (状态码, 解析后的 body 或原始文本)。4xx/5xx 也照常返回，不抛。"""
    data = None
    hdrs = ai_headers(url, headers)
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


# ------------------------------------------------------------------ SSE

#: 只断言"包含"：Starlette 会补 `; charset=utf-8`，把完整串写死会在换版本时变成假红。
SSE_CONTENT_TYPE = "text/event-stream"


def lower_headers(headers) -> dict[str, str]:
    """响应头转成小写键的 dict。HTTP 头名不区分大小写，而各层发送时的大小写并不一致。"""
    return {str(key).lower(): value for key, value in headers.items()}


def read_sse(url: str, payload, headers: dict | None = None, timeout: float = 30.0):
    """POST 一个 SSE 端点，把响应读成帧。

    返回 `(状态码, 响应头(小写键), [帧], 原始文本)`。状态码非 200 时帧为空、
    原始文本是错误体（kb-ai 的错误体是 JSON，不是事件流 —— 这正是 E 组第 17 条要断言的）。

    【为什么本脚本自带一份解析器，而不复用 kb-ai/tests/sse_parse.py】
    真机验收的价值在于**独立**：与单测共用同一份解析器的话，解析器自身的宽容
    会让两边一致地"通过"，这一层就白验了。而且这里要断言的比"能解回来"更硬 ——
    帧以空行结束、每帧只有一行 `data:`、中文没被转义，这些是**字节层面**的事实，
    任何一个"宽容"的解析器都会替它掩盖掉（详见 `run_e_group`）。

    【读到 done/error 就主动收尾】
    事件流是长连接，服务端不会关。等"对端关闭"再返回就是等一个永远不来的 EOF，
    所以看到 `done` 或 `error` 之后的那一行空行就 break。
    """
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    hdrs = {"Content-Type": "application/json; charset=utf-8"}
    hdrs.update(ai_headers(url, headers))
    request = urllib.request.Request(url, data=data, headers=hdrs, method="POST")

    try:
        response = urllib.request.urlopen(request, timeout=timeout)
    except urllib.error.HTTPError as exc:
        return exc.code, lower_headers(exc.headers), [], exc.read().decode("utf-8", "replace")
    except Exception as exc:  # 连不上
        return 0, {}, [], f"{type(exc).__name__}: {exc}"

    status = response.status
    headers_out = lower_headers(response.headers)
    frames: list[dict] = []
    chunks: list[str] = []
    current: dict = {}
    try:
        while len(frames) < 200:
            raw_line = response.readline()
            if not raw_line:
                break
            line = raw_line.decode("utf-8", "replace")
            chunks.append(line)
            stripped = line.rstrip("\r\n")
            if stripped == "":  # 空行 = 帧结束
                if current:
                    frames.append(current)
                    if current.get("event") in ("done", "error"):
                        break
                    current = {}
                continue
            if stripped.startswith(":"):  # 注释帧（心跳）
                continue
            field, _, value = stripped.partition(":")
            if value.startswith(" "):
                value = value[1:]
            if field == "event":
                current["event"] = value
            elif field == "data":
                # 按规范，同帧多个 data: 会被**用 \n 拼起来** —— 这里保留成列表，
                # 好让 `_payload` 按同一条规则还原，也让"是不是只有一行"可断言。
                current.setdefault("data", []).append(value)
    except Exception as exc:
        chunks.append(f"\n<读流中断：{type(exc).__name__}: {exc}>\n")
    finally:
        response.close()

    return status, headers_out, frames, "".join(chunks)


def _payload(frame: dict):
    """把帧的多个 `data:` 行按 EventSource 的规则拼起来解析；解不出来返回 None。"""
    try:
        return json.loads("\n".join(frame.get("data") or []))
    except ValueError:
        return None


def _event_names(frames: list[dict]) -> list[str]:
    return [str(frame.get("event")) for frame in frames]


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
            llm = health.get("llm") or {}
            check(
                "health 如实暴露 llm 能力（未接时 configured=false）——它与 embedding 是两件事",
                llm.get("configured") is False and llm.get("provider") == "none",
                f"provider={llm.get('provider')} configured={llm.get('configured')}",
            )
            print(f"         store={health.get('store')} bm25TokenCache={health.get('bm25TokenCache')}")
            print(f"         KB_AI_DATA_DIR={data_dir or '（未提供）'}")
        else:
            check("health 是 JSON", False, str(health)[:200])

        ran_store_groups = bool(scratch or KB_ALLOW_DIRTY)
        if not ran_store_groups:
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

        # ---------------------------------------------------------- E
        # 放在 D 前面：E 只依赖 kb-ai（被测对象），D 依赖另一台服务；
        # 把依赖外部服务的组放最后，D 被 SKIP 时前面的结论仍然完整。
        run_e_group(ran_store_groups)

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
    # 待定项⑮ 已定案（方案 B）：`auto` 是合法值，由 kb-ai 按能力挑落点。
    # 本组没有 embedding，所以 auto 会落到 bm25，召回刚 ingest 的那一片。
    auto_segs = (body or {}).get("segments") if isinstance(body, dict) else None
    check("retrievalMode=auto → 200（合法值：没接 embedding 时落到 bm25，效果与 bm25 一致）",
          status == 200 and bool(auto_segs),
          f"status={status} segments={len(auto_segs or [])}")

    status, body = call("POST", f"{KB_AI_APP}/ai/retrieve", {
        "question": query, "deptIds": [], "kbIds": ["5001"], "retrievalMode": "bm25",
    })
    check("空 deptIds → 400（它是权限过滤的唯一依据，没有安全解释）", status == 400,
          f"status={status} body={body}")


def run_e_group(has_data: bool) -> None:
    """`/ai/chat` 的真事件流。

    【本组最重要的一对反差】
    同一个接口，**能不能做这件事决定结果落在哪里**：
      - 没有模型 + 没召回 → 200，流里明确说"拒答"（`done.rejected=true`，`code=40003`）；
      - 没有模型 + 有召回 → **503**，连流都不开。
    如果实现成"先开流、再在流里报错"，第一种情况会变成"200 里躺着一个错误"，
    而 Java 侧拿不到状态码就只能当"已开始"处理。所以这两条必须一起验。
    """
    group("E. SSE 问答（/ai/chat 的真事件流，不经过 Java）")
    url = f"{KB_AI_APP}/ai/chat"
    trace = "live-chat-trace"

    # ---------------- E1 拒答路径：空 kbIds（fail-closed）----------------
    # 不依赖库里有没有切片，所以 B/C 被跳过时这条照跑。
    status, headers, frames, raw = read_sse(
        url,
        {
            "question": "年假有几天",
            "deptIds": ["1001"],
            "kbIds": [],
            "sessionId": "7001",
            "messageId": "900100000000000001",
            "retrievalMode": "bm25",
        },
        {"X-Trace-Id": trace},
    )
    check(
        "空 kbIds 的问答 → 200 + 事件流（fail-closed：不是报错，更不是「不限库」）",
        status == 200 and bool(frames),
        f"status={status} frames={len(frames)} raw={raw[:160]!r}",
    )
    if status != 200 or not frames:
        return

    expected = ["start", "stage", "retrieval", "stage", "delta", "done"]
    check(
        "拒答的事件序列就是 §3.6.5 里的那六个，顺序一致",
        _event_names(frames) == expected,
        f"实际={_event_names(frames)}",
    )

    # start / retrieval / delta / done 各只出现一次，所以按名字取不会撞；
    # 有两个 stage（retrieving + grading），这里不读它，撞了也无所谓。
    by_name = dict(zip(_event_names(frames), (_payload(frame) for frame in frames)))

    done = by_name.get("done") or {}
    check(
        "done 明确说了这是拒答（rejected=true + code=40003 —— Java 的拒答率就是拿这个码算的）",
        done.get("rejected") is True and done.get("code") == 40003,
        str(done),
    )

    check(
        "拒答的 delta 正文逐字是「未找到相关依据」（前端不需要为它特判）",
        (by_name.get("delta") or {}).get("text") == "未找到相关依据",
        repr((by_name.get("delta") or {}).get("text")),
    )

    start = by_name.get("start") or {}
    check(
        "start 带上了本次的 sessionId/messageId，且 traceId 与入站头一致（透传）",
        start.get("sessionId") == "7001"
        and start.get("messageId") == "900100000000000001"
        and start.get("traceId") == trace,
        str(start),
    )

    check(
        "retrieval 事件发了、且 segments 是空列表（空 kbIds 是「查了没结果」，不是「没查」）",
        (by_name.get("retrieval") or {}).get("segments") == [],
        str(by_name.get("retrieval")),
    )

    # ---- 字节层面的三条：宽容的解析器会把它们掩盖掉，所以必须单独断言 ----
    blocks = [block for block in raw.split("\n\n") if block.strip()]
    single_data_line = all(
        sum(1 for line in block.splitlines() if line.startswith("data:")) == 1 for block in blocks
    )
    check(
        "帧以空行结束、且每帧只有一行 data:（SSE 那两条「错了不报错」的规则）",
        raw.endswith("\n\n") and len(blocks) == len(frames) and single_data_line,
        f"结尾={raw[-4:]!r} blocks={len(blocks)} frames={len(frames)} 单行data={single_data_line}",
    )

    escaped = "\\u672a"  # "未" 的 JSON 转义形态
    check(
        "中文原样发出、不是 \\uXXXX 转义（Java 只搬字节不解析，日志里要能直接读）",
        "未找到相关依据" in raw and escaped not in raw,
        f"含明文={'未找到相关依据' in raw} 含转义={escaped in raw}",
    )

    check(
        "响应头就是 SSE 该有的：text/event-stream + X-Accel-Buffering: no + no-transform",
        SSE_CONTENT_TYPE in str(headers.get("content-type", ""))
        and headers.get("x-accel-buffering") == "no"
        and "no-transform" in str(headers.get("cache-control", "")),
        f"content-type={headers.get('content-type')} "
        f"x-accel-buffering={headers.get('x-accel-buffering')} "
        f"cache-control={headers.get('cache-control')}",
    )

    # ---------------- 以下三条要先"有召回" ----------------
    if not has_data:
        skip(
            "E 组第 17~19 条（有召回时的 503 / 权限反向 / 带头凭据）",
            "B/C 组没跑（没能在临时库上 ingest），库里没有可召回的切片，构造不出「有召回」的前提",
        )
        return

    recalled = {
        "question": "年假有几天",
        "deptIds": ["1001"],
        "kbIds": ["5001"],
        "sessionId": "7002",
        "messageId": "900100000000000002",
        "retrievalMode": "bm25",
    }

    # ---------------- E2 有召回但没有模型 → 503（而不是一条坏掉的流）----------------
    health = call("GET", f"{KB_AI_APP}/health")[1] or {}
    if ((health.get("llm") or {}).get("configured")) is True:
        skip(
            "有召回但没有模型 → 503",
            f"这台 kb-ai 真的配了模型（/health.llm.configured=true），这条对该实例不适用",
        )
    else:
        status, _, frames, raw = read_sse(url, recalled)
        check(
            "★ 有召回但没有模型 → 503（不是「200 然后流里说失败」）",
            status == 503 and frames == [],
            f"status={status} frames={len(frames)} raw={raw[:120]!r}",
        )
        body = json.loads(raw) if raw else {}
        message = str(body.get("message"))
        check(
            "503 的 error=llm_not_configured，且文案是「没凭据」那一支（给出两条配置路径）",
            body.get("error") == "llm_not_configured"
            and "未接任何大模型" in message
            and "还没有任何 LLM 实现类" not in message
            and "X-Ai-Api-Key" in message
            and "KB_AI_LLM_PROVIDER" in message,
            f"error={body.get('error')} message={message[:150]!r}",
        )

    # ---------------- E3 ★ 权限反向：chat 里的权限过滤必须与检索一致 ----------------
    status, _, frames, _ = read_sse(url, dict(recalled, deptIds=["1002"]))
    done = {}
    for frame in frames:
        if frame.get("event") == "done":
            done = _payload(frame) or {}
    check(
        "★ 换个部门问同一句 → 拒答（chat 的权限过滤与检索一致，不把别部门的切片喂给模型）",
        status == 200 and done.get("rejected") is True and done.get("code") == 40003,
        f"status={status} done={done}",
    )

    # ---------------- E4 ★ 带齐 X-Ai-* 头：走真实现、失败在流里给 error，且不泄露明文 Key ----------------
    # 2026-10-17 接上 OpenAI 兼容实现后，「还没有任何 LLM 实现类」这条 503 分支就不存在了：
    # 请求头带齐 X-Ai-Base-Url + X-Ai-Model 时，即使系统级 provider=none，build_provider 也会
    # 真的选 openai 实现去调。这里故意塞一个本机没装的模型（qwen2.5:7b）逼出上游失败，断言：
    # ① 在流里给 error 事件（code=40002 上游不可用），而不是 503 JSON「缺实现类」；
    # ② 报的是「上游不可用」而不是「没配凭据」；③ 明文 Key 不出现在任何响应里。
    fake_key = "sk-live-verify-0123456789abcdef"
    status, _, frames, raw = read_sse(
        url,
        recalled,
        {
            "X-Ai-Api-Key": fake_key,
            "X-Ai-Base-Url": "http://127.0.0.1:11434/v1",
            "X-Ai-Model": "qwen2.5:7b",
        },
    )
    err_frame = next((f for f in frames if f.get("event") == "error"), None)
    err = _payload(err_frame) if err_frame else {}
    message = str(err.get("message"))
    check(
        "★ 带齐 X-Ai-* 三头后走真实现：上游失败时在流里给 error 事件（code=40002），不是 503「缺实现类」",
        status == 200 and err_frame is not None and err.get("code") == 40002,
        f"status={status} err={err if err_frame else _event_names(frames)}",
    )
    check(
        "★ error 文案是「上游不可用」那一支（点名来源/baseUrl），不是「没配凭据」",
        bool(message) and "未接任何大模型" not in message,
        message[:150],
    )
    check(
        "★ 响应体里不含明文 Key（打码在 HTTP 边界上同样成立，不只是单测里的 __repr__）",
        fake_key not in raw,
        f"明文出现={fake_key in raw}",
    )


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
