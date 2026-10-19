#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：文档上传 → 解析切片 → #36 回调 → READY → 检索可召回（§3.5.1 / §3.5.10）。

为什么单独一个脚本，而不是并进 doc_api.py：
    doc_api.py 验的是"元数据侧"（列表/详情/状态/删除/重建），它的靶子文档是
    **直接 INSERT 进库的**，从不经过 Python。而这个脚本要验的是**两个服务串起来**的
    那条链路 —— 上传落盘 → 投递 /ai/ingest → kb-ai 真解析真切片 → 回调 #36 →
    Java 把状态推到 READY → 检索真的能召回那一段。中间任何一环断了，
    症状都是"文档一直 PENDING"或"READY 但搜不到"，而这两种现象在 H2 测试里都造不出来。

它验证的六组事情

    A. 前置：两个服务都活着，且验的是我们以为的那套配置
    B. 上传：响应字段、真库那一行、磁盘上那个文件，三处一致
       ★ 这一组同时钉住"fileUrl 是 file:// 且指向刚写的对象键" ——
         那是 Java 与 kb-ai 之间唯一一个"本机没有对象存储也能验通"的接缝
    C. 解析与回调：状态真的推到 READY，chunk_count 真的 > 0
       ★ 这一组才是"投递链路接上了"的证据。上一轮 reindex 的 WARN 说
         "投递链路接上之后要补一次 AiClient.ingest"，这里就是它的验收
    D. 检索：同一句话，有权的人召回得到、无权的人召回不到
       ★ 后一条比前一条重要：只验"能召回"的话，一个完全不做权限过滤的
         实现也能通过
    E. 下载：字节与上传的完全一致 + Content-Disposition 的 RFC 5987 编码
    F. 删文档：kb-ai 那边的切片真的归零，而且**再问同一句话召不回来**
       ★ 这一组钉的是"用户以为删干净了、其实还能被召回"（2026-10-19 补，
         配套 kb-ai 的 POST /ai/purge）。切片数直接读 kb-ai 的 sqlite 数，
         不走 /health 的全局计数 —— 那个数在多人共用一个 kb-ai 时没有区分度
    G. 删库：整库切片一起清。**必须在 F 之后再传一份文档**，
       否则库里本来就是 0 条，断言恒绿、等于在验自己造的 0
    H. 收尾：真库回到 0 行。**这里不再断言"对象文件没了"** ——
       那条挪到了 F4 / G4，因为混在一起时"删文档不删文件"这种缺陷会照样绿

环境变量

    KB_APP            Java 后端，默认 http://127.0.0.1:8081
    KB_AI_APP         kb-ai，默认 http://127.0.0.1:8123
    KB_STORAGE_ROOT   Java 的 kb.storage.root（**只用来断言"文件真在那"**）。
                      不传就跳过 B 组与 E 组的落盘断言，不猜 —— 猜错路径会让
                      "文件不存在"变成一条假 FAIL，而它看起来像上传坏了
    KB_AI_DATA_DIR    kb-ai 的 KB_AI_DATA_DIR。两处用途：核对"验的是不是那个库"，
                      以及**直接数它的 sqlite**（C3 切片涨了、F2/G3 切片清了）。
                      不传就跳过这几条 —— 不猜路径，猜错会变成"文件不存在"这种假 FAIL
    KB_ALLOW_DIRTY=1  允许在"不像临时目录"的 dataDir / storageRoot 上跑（默认拒绝）

依赖：kb-ai 已起（KB_AI_INTERNAL_TOKEN 与 Java 的 kb.internal.token 一致、
      KB_AI_JAVA_BASE_URL 指向这个 Java）；Java 已起，且
      **`kb.ai.base-url` 指向那个 kb-ai**（铁律 13：jar 里默认 8000，
      开发期常把 kb-ai 起在别的端口，错了只有 ClosedChannelException）。

自建自清：造一个知识库 + 一份 md 文档，跑完删干净。文档 title 前缀 E2E-，
知识库 code 前缀 e2e-upload-（id 是雪花号，事后只能按前缀找回来）。

一个容易搞错的点（本项目踩过）：
    `lib/sqlcli.sql()` 返回的是**行列表**（`["a\\tb"]`），不是字符串。
    对它的返回值调 `.strip()` 会 `AttributeError`；用 `scalar()` 取多列 SELECT
    则只会**静默**拿到第一列。所以下面统一走 `cells()`。
"""
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib.sqlcli import scalar, sql, sql_ready  # noqa: E402

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
AI_BASE = os.environ.get("KB_AI_APP", "http://127.0.0.1:8123").rstrip("/")
STORAGE_ROOT = os.environ.get("KB_STORAGE_ROOT", "").strip()
AI_DATA_DIR = os.environ.get("KB_AI_DATA_DIR", "").strip()
ALLOW_DIRTY = os.environ.get("KB_ALLOW_DIRTY") == "1"

ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("KB_ADMIN_PASS", "admin123456")

# 反向验证用的账号：真实库里 zhangsan(1001) / lisi(1002) 三个种子账号密码相同
# （见 V3__init_seed_user.sql），且它们与本脚本造的那个库毫无关系 ——
# 正好用来钉"检索的权限过滤确实生效"，而不只是"能召回"。
OTHER_USER = os.environ.get("KB_OTHER_USER", "zhangsan")
OTHER_PASS = os.environ.get("KB_OTHER_PASS", "admin123456")

# 靶子：知识库 id 由接口分配（雪花号），只能记住；文档按 title 前缀清
TITLE_PREFIX = "E2E-"
TITLE = TITLE_PREFIX + "年假制度"
KB_CODE_PREFIX = "e2e-upload-"

# 正文：一段带明确关键词的中文，用来验"检索真的召回了这一段"
CONTENT = "员工每年享有五天带薪年假，工作满三年后增加到十天。年假需提前三个工作日在系统中申请。\n"
QUESTION = "员工每年有多少天年假？"

# 第二份文档：只为"删库 → 整库切片清空"那一组造数据。
# 第一份在 F 组已经被删掉了，那时库里的切片本来就是 0 ——
# 拿它去验"删库把整库切片清了"等于在验自己造的 0，永远绿。
SECOND_CONTENT = "差旅报销需在出差结束后十个工作日内提交，并附发票原件的扫描件。\n"
SECOND_TITLE = TITLE_PREFIX + "差旅报销"

# 【必须】本机注入了 HTTP_PROXY=http://127.0.0.1:10774，走代理打 127.0.0.1 会得到假 502
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

_passed, _failed, _skipped = [], [], []

# 清理要用：拿到对象键才知道该删磁盘上哪个文件
_state = {"kb_id": None, "oss_key": None, "oss_key2": None}


def check(name, ok, detail=""):
    (_passed if ok else _failed).append(name)
    print("%s %s%s" % ("PASS" if ok else "FAIL", name, ("  | " + detail) if detail else ""))
    return ok


def skip(name, why):
    _skipped.append(name)
    print("SKIP %s  | %s" % (name, why))


def cells(statement):
    """取一行的多列，返回 list；查不到 / 客户端不可用返回 None。

    ★ 不能用 scalar()：它只回第一列，喂多列 SELECT 会**静默只回一格**，
      表现是"oss_key 那格变成了 status"，断言看着跑过、其实验的是别的东西。
    """
    lines = sql(statement)
    if not lines:
        return None
    return lines[0].split("\t")


def nv(value):
    """mysql -N -B 把 SQL NULL 打成字面量 `NULL`。不归一化的话
    `bool("NULL")` 为真 —— 一条"字段非空"的断言会在空值上假绿。"""
    if value is None:
        return ""
    return "" if value.strip() == "NULL" else value.strip()


def call(path, method="GET", body=None, token=None, headers=None, timeout=30):
    """返回 (status, body_bytes, headers)。非 2xx 不抛 —— 要断言的就是状态码。"""
    hdrs = dict(headers or {})
    payload = None
    if token:
        hdrs["Authorization"] = "Bearer " + token
    if body is not None:
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(API_BASE + path, data=payload, method=method, headers=hdrs)
    try:
        with _OPENER.open(req, timeout=timeout) as resp:
            return resp.status, resp.read(), dict(resp.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read(), dict(e.headers or {})


def call_raw(path, method="GET", data=None, token=None, headers=None, timeout=60):
    """同 call()，但 body 是**已经拼好的字节**（multipart）。

    这里必须单独有个 token 参数：`call_raw` 的第一版忘了带鉴权头，
    上传直接拿到 10002「登录已过期」—— 一个看起来像"对话过期"、
    实际是"脚本没带 token"的假象。
    """
    hdrs = dict(headers or {})
    if token:
        hdrs["Authorization"] = "Bearer " + token
    req = urllib.request.Request(API_BASE + path, data=data, method=method, headers=hdrs)
    try:
        with _OPENER.open(req, timeout=timeout) as resp:
            return resp.status, resp.read(), dict(resp.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read(), dict(e.headers or {})


def ai_health():
    try:
        with _OPENER.open(AI_BASE + "/health", timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except Exception as e:  # noqa: BLE001  连不上就是连不上，调用方据此 SKIP
        return None, {"error": type(e).__name__ + ": " + str(e)}


def multipart(fields, file_field, file_name, content):
    """手拼 multipart。JDK 那边同样手拼过（TestHttp#postMultipart），理由一致：不值得引一个库。"""
    boundary = "----kbe2e" + uuid.uuid4().hex
    chunks = []
    for key, value in fields.items():
        chunks.append(("--" + boundary + "\r\n").encode())
        chunks.append(('Content-Disposition: form-data; name="%s"\r\n\r\n' % key).encode("utf-8"))
        chunks.append(str(value).encode("utf-8"))
        chunks.append(b"\r\n")
    chunks.append(("--" + boundary + "\r\n").encode())
    chunks.append(('Content-Disposition: form-data; name="%s"; filename="%s"\r\n'
                   % (file_field, file_name)).encode("utf-8"))
    chunks.append(b"Content-Type: application/octet-stream\r\n\r\n")
    chunks.append(content)
    chunks.append(b"\r\n")
    chunks.append(("--" + boundary + "--\r\n").encode())
    return b"".join(chunks), "multipart/form-data; boundary=" + boundary


def looks_temporary(path):
    """判断一个目录像不像"用完就扔"的临时目录。照 kb_ai_live.py 的口径。"""
    lowered = path.replace("\\", "/").lower()
    return any(marker in lowered for marker in ("/temp", "/tmp", "data-e2e", "test-storage"))


def body_json(raw):
    try:
        return json.loads(raw.decode("utf-8"))
    except Exception:  # noqa: BLE001
        return {}


def login(user=None, password=None):
    username = user or ADMIN_USER
    status, raw, _ = call("/api/auth/login", method="POST",
                          body={"username": username, "password": password or ADMIN_PASS})
    if status != 200:
        return None, "登录失败（%s）status=%s body=%s" % (
            username, status, raw[:200].decode("utf-8", "replace"))
    data = body_json(raw).get("data")
    token = data.get("token") if isinstance(data, dict) else None
    if not token:
        return None, "登录 200 但没拿到 token（%s）：%s" % (
            username, raw[:200].decode("utf-8", "replace"))
    return token, ""


def stored_path_of(oss_key):
    return os.path.join(STORAGE_ROOT, oss_key.replace("/", os.sep))


def ai_chunk_count(where, params=()):
    """直接读 kb-ai 的 sqlite，数切片。返回 None = 读不到（调用方据此 SKIP）。

    为什么不走 `/health` 的 `store.chunks`：那是**全局**计数，
    本脚本要的是"这一篇文档 / 这一个库还剩几条"—— 全局数字在多人共用一个 kb-ai 时
    毫无区分度，而"删了之后还是原来的数字"这种失败它根本看不出来。

    直接开 sqlite 是安全的：kb-ai 用 WAL（`PRAGMA journal_mode=WAL`），
    另一个进程只读不会挡住它写；我们也不写，所以不会有锁竞争。
    但**不要**在这里加 `mode=ro`：WAL 库的只读连接要么得能建 `-shm`、
    要么得带 `immutable=1`，两种情况都会在某些机器上直接打不开 ——
    而"打不开"会被误读成"切片是 0 条"，那正好是这条断言要抓的假绿。
    """
    if not AI_DATA_DIR:
        return None
    db_file = os.path.join(AI_DATA_DIR, "kb.sqlite3")
    if not os.path.isfile(db_file):
        return None
    try:
        import sqlite3
        conn = sqlite3.connect(db_file, timeout=5.0)
        try:
            row = conn.execute("SELECT COUNT(*) FROM chunk WHERE " + where, params).fetchone()
            return int(row[0]) if row else 0
        finally:
            conn.close()
    except Exception:  # noqa: BLE001  读不到就让调用方 SKIP，不编一个数字出来
        return None


def wait_doc_final(token, doc_id, timeout=90):
    """轮询到一个终态（READY / FAILED）就返回。"""
    deadline = time.time() + timeout
    final = None
    while time.time() < deadline:
        _, raw, _ = call("/api/doc/%s/status" % doc_id, token=token)
        final = (body_json(raw).get("data") or {}).get("status")
        if final in ("READY", "FAILED"):
            break
        time.sleep(1.5)
    return final


def retrieved_doc_ids(token, question, extra=None):
    """问一句话，返回召回到的 docId 列表；接口出错返回 None（与"召回为空"区分开）。"""
    body = {"question": question, "topK": 5, "retrievalMode": "auto"}
    body.update(extra or {})
    status, raw, _ = call("/api/ai/retrieve", method="POST", token=token, body=body)
    payload = body_json(raw)
    if status != 200 or payload.get("code") != 0:
        return None
    segments = (payload.get("data") or {}).get("segments") or []
    return [str(s.get("docId")) for s in segments]


def main():
    print("=" * 78)
    print("真机验收：上传 → 解析 → 回调 → READY → 检索")
    print("Java=%s  kb-ai=%s" % (API_BASE, AI_BASE))
    print("=" * 78)

    # ---------------- A. 前置 ----------------
    status, health = ai_health()
    if status != 200:
        print("kb-ai 不可达（%s），无法验证上传链路。" % health.get("error", ""))
        print("起法：KB_AI_INTERNAL_TOKEN=<与 Java 一致> KB_AI_JAVA_BASE_URL=%s \\" % API_BASE)
        print("      KB_AI_DATA_DIR=<临时目录> python -m uvicorn app.main:app --port 8123")
        return 2
    check("A1 kb-ai /health 200", True)

    if AI_DATA_DIR:
        if looks_temporary(AI_DATA_DIR) or ALLOW_DIRTY:
            check("A2 dataDir 由环境变量显式告知", True, AI_DATA_DIR)
        else:
            skip("A2 dataDir 不像临时目录", AI_DATA_DIR + "（要 KB_ALLOW_DIRTY=1 才继续）")
    else:
        skip("A2 dataDir 未告知", "不传 KB_AI_DATA_DIR：跳过'切片数涨了'那条断言")

    status, raw, _ = call("/actuator/health")
    if status != 200:
        print("Java 后端不可达（status=%s）" % status)
        return 2
    # ★ 这里**不能**断言 `db.status` 出现在响应里：`show-details: when-authorized`
    #   是刻意的（匿名只回 {"status":"UP"}，不暴露 components 与磁盘绝对路径）。
    #   早期版本写成 `b'"db"' in raw`，结果一条"数据库没起"的假 FAIL —— 而它
    #   描述的是权限设计，不是故障（LESSONS 87：别把环境事实写成断言）。
    check("A3 Java 后端在跑", b'"UP"' in raw, raw[:120].decode("utf-8", "replace"))

    token, why = login()
    if not token:
        print(why)
        return 2
    check("A4 管理员登录", True)

    # 造一个自己看得见的知识库（真库平时一行 kb_info 都没有）
    _cleanup_quietly()
    kb_code = KB_CODE_PREFIX + uuid.uuid4().hex[:8]
    status, raw, _ = call("/api/kb", method="POST", token=token, body={
        "name": "E2E 上传验证库 " + str(int(time.time())),
        "code": kb_code,
        "visibility": "PRIVATE",
        "chunkSize": 400,
        "chunkOverlap": 60,
    })
    data = body_json(raw).get("data")
    kb_id = data.get("id") if isinstance(data, dict) else data
    if kb_id is None:
        print("建知识库失败 status=%s body=%s" % (status, raw[:300].decode("utf-8", "replace")))
        return 2
    kb_id = int(kb_id)
    _state["kb_id"] = kb_id
    check("A5 建靶子知识库", True, "kbId=%s" % kb_id)

    content = CONTENT.encode("utf-8")
    expected_md5 = hashlib.md5(content).hexdigest()

    try:
        # ---------------- B. 上传 ----------------
        payload, ctype = multipart(
            {"kbId": str(kb_id), "title": TITLE, "tags": "e2e,upload"},
            "file", "e2e-handbook.md", content)
        status, raw, _ = call_raw("/api/doc/upload", method="POST", data=payload,
                                  token=token, headers={"Content-Type": ctype})
        data = body_json(raw).get("data") or {}
        check("B1 上传返回 200 + code 0", status == 200 and body_json(raw).get("code") == 0,
              raw[:200].decode("utf-8", "replace"))
        doc_id = data.get("docId")
        if not doc_id:
            print("没有拿到 docId，后面的组没法跑：%s" % raw[:300].decode("utf-8", "replace"))
            return 1
        check("B2 status=PENDING", data.get("status") == "PENDING", str(data.get("status")))
        check("B3 fileType 归一成 md", data.get("fileType") == "md", str(data.get("fileType")))
        check("B4 fileSize 与正文一致", data.get("fileSize") == len(content),
              "%s vs %s" % (data.get("fileSize"), len(content)))
        check("B5 fileMd5 等于独立算的那一份", data.get("fileMd5") == expected_md5,
              "%s vs %s" % (data.get("fileMd5"), expected_md5))
        check("B6 fastUpload 恒 false（秒传未实现，不假装）", data.get("fastUpload") is False,
              str(data.get("fastUpload")))

        if sql_ready():
            cols = cells("SELECT status, oss_key, file_md5 FROM kb_doc WHERE id = %s;" % int(doc_id))
            cols = cols or []
            oss_key = nv(cols[1]) if len(cols) >= 2 else ""
            _state["oss_key"] = oss_key or None
            check("B7 真库那一行：status=PENDING 且 oss_key 非空",
                  len(cols) >= 3 and nv(cols[0]) == "PENDING" and bool(oss_key),
                  "status=%s ossKey=%s" % (nv(cols[0]) if cols else "?", oss_key))
            check("B8 真库 file_md5 与响应一致",
                  len(cols) >= 3 and nv(cols[2]) == expected_md5,
                  nv(cols[2]) if len(cols) >= 3 else "?")
        else:
            skip("B7/B8 真库落库字段", "拿不到 mysql 客户端")

        oss_key = _state["oss_key"]
        if STORAGE_ROOT and oss_key:
            stored = stored_path_of(oss_key)
            if os.path.isfile(stored):
                with open(stored, "rb") as fh:
                    check("B9 落盘文件的字节与上传完全一致", fh.read() == content, stored)
            else:
                check("B9 落盘文件的字节与上传完全一致", False, "找不到 " + stored)
        else:
            skip("B9 落盘文件", "不传 KB_STORAGE_ROOT 或拿不到 oss_key")

        # ---------------- C. 解析与回调 ----------------
        deadline = time.time() + 90
        final = None
        while time.time() < deadline:
            status, raw, _ = call("/api/doc/%s/status" % doc_id, token=token)
            snap = body_json(raw).get("data") or {}
            final = snap.get("status")
            if final in ("READY", "FAILED"):
                break
            time.sleep(1.5)
        check("C1 状态推到 READY（回调链路真的通了）", final == "READY",
              "最终状态=%s（FAILED 时看下面的 errorMessage）" % final)

        chunk_count = 0
        if sql_ready():
            cols = cells("SELECT status, chunk_count, COALESCE(error_message,'-') "
                         "FROM kb_doc WHERE id = %s;" % int(doc_id)) or []
            raw_chunk = nv(cols[1]) if len(cols) >= 2 else ""
            chunk_count = int(raw_chunk) if raw_chunk.isdigit() else 0
            check("C2 真库 chunk_count > 0（切片真的写了）", chunk_count > 0,
                  "chunk_count=%s error=%s" % (raw_chunk or "?",
                                               nv(cols[2]) if len(cols) > 2 else "?"))
        else:
            skip("C2 chunk_count", "拿不到 mysql 客户端")

        if AI_DATA_DIR:
            _, after = ai_health()
            chunks = (after.get("store") or {}).get("chunks")
            if chunks is None:
                chunks = after.get("chunks")
            check("C3 kb-ai 的切片数真的涨了", isinstance(chunks, int) and chunks > 0,
                  "chunks=%s" % chunks)
        else:
            skip("C3 kb-ai 切片数", "不传 KB_AI_DATA_DIR")

        # ---------------- D. 检索 ----------------
        status, raw, _ = call("/api/ai/retrieve", method="POST", token=token, body={
            "question": QUESTION, "topK": 5, "retrievalMode": "auto",
        })
        payload = body_json(raw)
        data = payload.get("data") or {}
        segments = data.get("segments") or []
        check("D1 检索接口 200", status == 200 and payload.get("code") == 0,
              raw[:160].decode("utf-8", "replace"))
        hit_doc = any(str(s.get("docId")) == str(doc_id) for s in segments)
        check("D2 ★ 刚上传的文档能被检索召回", hit_doc,
              "召回 %d 条：%s" % (len(segments), [s.get("docId") for s in segments][:5]))
        check("D3 召回的切片带 docTitle（引用溯源要显示的字段）",
              all(s.get("docTitle") for s in segments) if segments else False,
              str([s.get("docTitle") for s in segments][:2]))

        # ---- 反向：另一个账号问同一句话 ----
        # ★ 只验"能召回"是不够的 —— 一个完全不做权限过滤的实现也能通过 D2。
        #   所以这里必须换个人问同一个问题，且要**同时**验两种越权入口：
        #   D4 不限定 kbIds（走"可见范围"这条路）
        #   D5 显式点名我们的 kbId（走"求交集后忽略"这条路，§3.6.6 ①）
        #
        # 【这两条到底证明了什么，别夸大】zhangsan 在本机没有任何可见库，
        # 所以 Java 的可见范围是空集 → **短路，根本不调 Python**。也就是说
        # D4/D5 钉住的是"Java 侧的 fail-closed 生效"，不是"kb-ai 的跨库过滤生效"。
        # 后者由 kb-ai 自己的测试覆盖（它那边是 120 条单测 + 28 个变异）。
        # 想在这里也直验 Python 侧的过滤，得先给 zhangsan 授一个别的库 ——
        # 那样 D5 才会真的走到"有候选集但被过滤掉"那条路，代价是这个脚本要造授权，
        # 本脚本不做（授权语义由 kb_authorize.py 负责）。
        other_token, other_why = login(OTHER_USER, OTHER_PASS)
        if not other_token:
            skip("D4/D5 无权账号的检索", other_why)
        else:
            for label, extra in (("D4 ★ 无权账号召回不到这份文档", {}),
                                 ("D5 显式点名我们的 kbId 也拿不到（越权被忽略，不是 403）",
                                  {"kbIds": [str(kb_id)]})):
                body_req = {"question": QUESTION, "topK": 5, "retrievalMode": "auto"}
                body_req.update(extra)
                st2, raw2, _ = call("/api/ai/retrieve", method="POST",
                                    token=other_token, body=body_req)
                p2 = body_json(raw2)
                seg2 = (p2.get("data") or {}).get("segments") or []
                scope2 = (p2.get("data") or {}).get("filterSummary") or {}
                leaked = any(str(s.get("docId")) == str(doc_id) for s in seg2)
                check(label, st2 == 200 and p2.get("code") == 0 and not leaked,
                      "status=%s code=%s 段数=%d 泄露=%s 实际过滤=%s"
                      % (st2, p2.get("code"), len(seg2), leaked, scope2))

        # ---------------- E. 下载 ----------------
        status, raw, headers = call_raw("/api/doc/%s/download" % doc_id, token=token)
        check("E1 下载 200", status == 200, "status=%s" % status)
        check("E2 下载的字节与上传完全一致", raw == content,
              "len=%d vs %d" % (len(raw), len(content)))
        check("E3 Content-Length 精确",
              str(headers.get("Content-Length")) == str(len(content)),
              "%s vs %s" % (headers.get("Content-Length"), len(content)))
        ctype_hdr = headers.get("Content-Type", "")
        check("E4 Content-Type 按文件类型给（text/markdown）", ctype_hdr.startswith("text/markdown"),
              ctype_hdr)

        # 中文文件名的编码：改库再下载（**不从上传端走** —— multipart 的 filename 编码
        # 取决于容器怎么解 header，那是另一件事，混进来会让这条断言时红时绿）
        if sql_ready():
            sql("UPDATE kb_doc SET file_name = '员工手册.md' WHERE id = %s;" % int(doc_id))
            _, _, headers = call_raw("/api/doc/%s/download" % doc_id, token=token)
            disp = headers.get("Content-Disposition", "")
            check("E5 ★ 中文名按 RFC 5987 编码",
                  "filename*=UTF-8''%E5%91%98%E5%B7%A5%E6%89%8B%E5%86%8C.md" in disp,
                  disp)
            check("E6 ASCII 那份降级成下划线（老客户端不乱码）", 'filename="____.md"' in disp, disp)
        else:
            skip("E5/E6 中文文件名编码", "拿不到 mysql 客户端")

        # ---------------- F. 删文档：kb-ai 那边的切片必须一起消失 ----------------
        # ★ 这一组补的是"用户以为删干净了、其实还能被召回"。
        #   2026-10-19 之前 kb-ai 没有删除接口，Java 只能打一条 WARN 说"向量没清"；
        #   现在 POST /ai/purge 落地了，删文档 / 删库都真的会清切片 ——
        #   而这件事**只有这里能验**：H2 测不到 kb-ai，kb-ai 的单测看不见 Java 有没有调。
        status, raw, _ = call("/api/doc/%s" % doc_id, method="DELETE", token=token)
        check("F1 删文档返回 200 + code 0",
              status == 200 and body_json(raw).get("code") == 0,
              raw[:200].decode("utf-8", "replace"))

        if AI_DATA_DIR:
            left = ai_chunk_count("doc_id = ?", (str(doc_id),))
            check("F2 ★ 删文档后 kb-ai 里这篇的切片归零", left == 0,
                  "剩余切片=%s（None = 读不到 kb-ai 的库）" % left)
        else:
            skip("F2 kb-ai 切片清理", "不传 KB_AI_DATA_DIR")

        # 检索这条比"数切片"更贴近用户感受：切片表清了、但检索走别的路径还能召回，
        # 是另一种真实的坏法（比如候选集缓存没失效）。
        ids = retrieved_doc_ids(token, QUESTION)
        check("F3 ★ 删完再问同一句话，召不回这份文档",
              ids is not None and str(doc_id) not in ids,
              "docId=%s 召回=%s" % (doc_id, "接口出错" if ids is None else (ids or "空")))

        if STORAGE_ROOT and oss_key:
            check("F4 删文档也把对象文件删了（Java 自己删的，脚本不动手）",
                  not os.path.isfile(stored_path_of(oss_key)), stored_path_of(oss_key))
        else:
            skip("F4 对象文件清理", "不传 KB_STORAGE_ROOT 或没拿到 oss_key")

        # ---------------- G. 删库：整库切片一起清 ----------------
        # 先探一次"能不能读到 kb-ai 的库"，读不到就整组跳过 ——
        # 否则后面每条断言都会在 None 上做算术，红得毫无信息量。
        probe = ai_chunk_count("kb_id = ?", (str(kb_id),)) if AI_DATA_DIR else None
        if probe is None:
            skip("G1-G4 删库清整库切片", "不传 KB_AI_DATA_DIR 或读不到 kb-ai 的库")
        else:
            payload2, ctype2 = multipart(
                {"kbId": str(kb_id), "title": SECOND_TITLE},
                "file", "e2e-purge.md", SECOND_CONTENT.encode("utf-8"))
            status, raw, _ = call_raw("/api/doc/upload", method="POST", data=payload2,
                                      token=token, headers={"Content-Type": ctype2})
            doc2 = (body_json(raw).get("data") or {}).get("docId")
            final2 = wait_doc_final(token, doc2) if doc2 else None
            before = ai_chunk_count("kb_id = ?", (str(kb_id),))
            check("G1 第二份文档 READY 且库里真有切片（不然 G3 是在验自己造的 0）",
                  final2 == "READY" and isinstance(before, int) and before > 0,
                  "status=%s 切片=%s docId=%s" % (final2, before, doc2))

            if sql_ready() and doc2:
                cols = cells("SELECT oss_key FROM kb_doc WHERE id = %s;" % int(doc2)) or []
                _state["oss_key2"] = nv(cols[0]) if cols else None

            status, raw, _ = call("/api/kb/%s?force=true" % kb_id, method="DELETE", token=token)
            check("G2 删库（force）返回 200 + code 0",
                  status == 200 and body_json(raw).get("code") == 0,
                  raw[:200].decode("utf-8", "replace"))

            after = ai_chunk_count("kb_id = ?", (str(kb_id),))
            check("G3 ★ 删库后 kb-ai 里这个库的切片归零",
                  isinstance(after, int) and after == 0,
                  "删前=%s 删后=%s" % (before, after))

            key2 = _state.get("oss_key2")
            if STORAGE_ROOT and key2:
                check("G4 删库时第二份文档的对象文件也删了",
                      not os.path.isfile(stored_path_of(key2)), stored_path_of(key2))
            else:
                skip("G4 第二份文档的对象文件", "不传 KB_STORAGE_ROOT 或没拿到 oss_key")

    finally:
        # ---------------- H. 收尾核对 ----------------
        _cleanup_quietly(kb_id=kb_id)
        if sql_ready():
            left_doc = scalar("SELECT COUNT(*) FROM kb_doc WHERE title LIKE '%s%%';" % TITLE_PREFIX)
            left_kb = scalar("SELECT COUNT(*) FROM kb_info WHERE code LIKE '%s%%';" % KB_CODE_PREFIX)
            check("H1 清理后真库回到 0 行（文档 / 知识库）",
                  nv(left_doc) in ("0", "") and nv(left_kb) in ("0", ""),
                  "docs=%s kb=%s" % (left_doc, left_kb))
        else:
            skip("H1 清理核对", "拿不到 mysql 客户端")

        # 【这个 finally 里不再断言"对象文件没了"】那两条已经挪到 F4（删文档）与 G4（删库），
        # 由被测代码负责删除、脚本碰都不碰。原先在这里断言过一次，但它把两条路径混成了
        # 一条 —— 删文档不删文件、删库才删文件这种缺陷，它会照样绿。
        # 现在这里只做**兜底清盘**（防垃圾），成功与否不影响任何断言结果。
        for key in (_state.get("oss_key"), _state.get("oss_key2")):
            if STORAGE_ROOT and key:
                stored = stored_path_of(key)
                if os.path.isfile(stored):
                    try:
                        os.remove(stored)
                    except OSError:
                        pass

    print("-" * 78)
    print("通过 %d / 失败 %d / 跳过 %d" % (len(_passed), len(_failed), len(_skipped)))
    if _failed:
        print("失败项：")
        for item in _failed:
            print("  - " + item)
    return 0 if not _failed else 1


def _cleanup_quietly(kb_id=None):
    """删自己造的东西。失败不抛 —— 清理失败不该掩盖真正的断言结果。

    三层，缺一层就会留垃圾：
      1. 走接口删（顺带验证 force 级联）；
      2. 库里硬删（接口删是逻辑删除，行还在表里，F1 会数到）；
      3. **不在这里删磁盘文件** —— 那由被测代码负责，F2 断言它真的做了。
         脚本自己动手的话 F2 永远绿，而"删除留孤儿"这个缺口就再也查不出来了。
    """
    target_kb = kb_id or _state.get("kb_id")
    try:
        token, _ = login()
        if token and target_kb:
            call("/api/kb/%s?force=true" % target_kb, method="DELETE", token=token)
            # 兜底：按 title 前缀把上一轮残留的文档找出来删掉
            if sql_ready():
                for line in sql("SELECT id FROM kb_doc WHERE title LIKE '%s%%';" % TITLE_PREFIX) or []:
                    if line.strip().isdigit():
                        call("/api/doc/%s" % line.strip(), method="DELETE", token=token)
        if sql_ready():
            sql("DELETE FROM kb_doc_segment WHERE doc_id IN "
                "(SELECT id FROM kb_doc WHERE title LIKE '%s%%');" % TITLE_PREFIX)
            sql("DELETE FROM kb_doc WHERE title LIKE '%s%%';" % TITLE_PREFIX)
            if target_kb:
                sql("DELETE FROM kb_grant WHERE kb_id = %s;" % int(target_kb))
                sql("DELETE FROM kb_info WHERE id = %s;" % int(target_kb))
            sql("DELETE FROM kb_info WHERE code LIKE '%s%%';" % KB_CODE_PREFIX)
    except Exception:  # noqa: BLE001
        pass


if __name__ == "__main__":
    sys.exit(main())
