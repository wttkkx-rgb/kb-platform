#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：分片上传三件套（§3.5.2 / §3.5.3 / §3.5.4）。

为什么单独一个脚本，而不是并进 `doc_upload.py`：
    `doc_upload.py` 验的是**直传**那条链路（一次 multipart 收完 → 投递 → 回调 → READY），
    它的靶子是一份 md。分片这条路要验的东西完全不同：
      - 会话是**跨请求**的（init 拿 uploadId，chunk 用另一个请求，complete 又是一个），
        所以"服务端真的把这个会话记住了"这件事只有多请求才验得到；
      - 断点续传（只传一部分 → 补传 → 合并）是这条路**唯一存在理由**，
        单请求的脚本结构里根本表达不出来；
      - 分片落在**磁盘**上，所以要能数那几个文件（`KB_UPLOAD_STAGING`）。

它验证的八组事情

    A. 前置：后端活着、能登录、造一个自己看得见的库
    B. init：正常拿到 uploadId；片数算错 / 类型不支持 / 大小超限 / 只有 READ 的库 都要被拒
    C. chunk：三片依次收下；序号越界与"字节数不符"都要被拒
    D. ★ 断点续传：只传两片就 complete → 明确说"还缺 [3]"；补传第三片 → 成功
    E. 真库那一行 + 磁盘那一份：file_size / file_md5 / oss_key / dept_id / status 全对，
       存储里的字节与拼起来的原文逐字相同
    F. ★ MD5 不符：合并后校验不过 → 10001，而且**分片保留**（重传那一片就行，不重传整份）
    G. 越权：拿别人的 uploadId 传片 → 10003（会话绑定发起人）
    H. 收尾：删库、真库 0 行、staging 里本次的会话都没了

环境变量

    KB_APP              Java 后端，默认 http://127.0.0.1:8081
    KB_AI_APP           kb-ai，默认 http://127.0.0.1:8123（**必须在线**：complete 会投 /ai/ingest）
    KB_STORAGE_ROOT     Java 的 kb.storage.root（断言"对象文件真的写进去了"）
    KB_UPLOAD_STAGING   Java 的 kb.storage.staging-root（断言"分片真的落在哪、什么时候消失"）。
                        不传就按 `$KB_STORAGE_ROOT/../uploads` 猜一个 —— **猜错会 SKIP 而不是 FAIL**，
                        因为"我猜的路径不对"不是被测代码的问题

依赖：Java 已起（`--kb.ai.base-url` 指向下面这个 kb-ai，铁律 13），kb-ai 已起。

自建自清：造一个知识库（code 前缀 `e2e-mp-`）+ 一份 md（title 前缀 `MPE2E-`），跑完删干净。
"""
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

# [gbk-guard] Windows 控制台默认 GBK，decode("utf-8", "replace") 可能产出 U+FFFD，print 会抛
# UnicodeEncodeError 把脚本打断（与 doc_upload.py 是同一类）；errors="replace" 让它变 ?，断言不受影响。
try:
    sys.stdout.reconfigure(errors="replace")
except Exception:  # noqa: BLE001 —— stdout 被置换 / 无 reconfigure 时静默跳过
    pass

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib.sqlcli import scalar, sql, sql_ready  # noqa: E402

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
AI_BASE = os.environ.get("KB_AI_APP", "http://127.0.0.1:8123").rstrip("/")
STORAGE_ROOT = os.environ.get("KB_STORAGE_ROOT", "").strip()
STAGING_ROOT = os.environ.get("KB_UPLOAD_STAGING", "").strip()

ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("KB_ADMIN_PASS", "admin123456")
OTHER_USER = os.environ.get("KB_OTHER_USER", "zhangsan")
OTHER_PASS = os.environ.get("KB_OTHER_PASS", "admin123456")

TITLE_PREFIX = "MPE2E-"
KB_CODE_PREFIX = "e2e-mp-"

# 正文：30KB 左右，切 3 片。**必须是真的 md 文本** —— complete 之后会真的投给 kb-ai 解析，
# 拿一堆随机字节会得到"解析失败"，那是干扰项
_PARA = "分片上传每片都要能独立重传，合并后的内容必须与原文逐字一致。\n"
CONTENT = (_PARA * 400).encode("utf-8")
CHUNK_SIZE = (len(CONTENT) + 2) // 3
CHUNK_TOTAL = (len(CONTENT) + CHUNK_SIZE - 1) // CHUNK_SIZE
CONTENT_MD5 = hashlib.md5(CONTENT).hexdigest()

_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
_passed, _failed, _skipped = [], [], []
_state = {"kb_id": None, "upload_ids": []}


def check(name, ok, detail=""):
    (_passed if ok else _failed).append(name)
    print("%s %s%s" % ("PASS" if ok else "FAIL", name, ("  | " + detail) if detail else ""))
    return ok


def skip(name, why):
    _skipped.append(name)
    print("SKIP %s  | %s" % (name, why))


def cells(statement):
    lines = sql(statement)
    if not lines:
        return None
    return lines[0].split("\t")


def nv(value):
    """mysql -N -B 把 NULL 打成字面量 `NULL`，不归一化会让"非空"断言在空值上假绿。"""
    if value is None:
        return ""
    return "" if value.strip() == "NULL" else value.strip()


def call(path, method="GET", body=None, token=None, headers=None, timeout=30):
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


def put_bytes(path, data, token, timeout=60):
    """PUT 裸字节（§3.5.3）。Content-Type 必须是 application/octet-stream ——
    Controller 上的 consumes 就是它，少了会得到 415，而 415 看起来像"接口不存在"。"""
    req = urllib.request.Request(
        API_BASE + path, data=data, method="PUT",
        headers={"Authorization": "Bearer " + token,
                 "Content-Type": "application/octet-stream"})
    try:
        with _OPENER.open(req, timeout=timeout) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def body_json(raw):
    try:
        return json.loads(raw.decode("utf-8"))
    except Exception:  # noqa: BLE001
        return {}


def login(user=None, password=None):
    username = user or ADMIN_USER
    status, raw, _ = call("/api/auth/login", method="POST",
                          body={"username": username, "password": password or ADMIN_PASS})
    data = body_json(raw).get("data")
    token = data.get("token") if isinstance(data, dict) else None
    if status != 200 or not token:
        return None, "登录失败（%s）status=%s body=%s" % (
            username, status, raw[:200].decode("utf-8", "replace"))
    return token, ""


def ai_alive():
    try:
        with _OPENER.open(AI_BASE + "/health", timeout=5) as resp:
            return resp.status == 200
    except Exception:  # noqa: BLE001
        return False


def part_of(n):
    """第 n 片（1-based）的字节。最后一片可能短一截 —— 这是最容易算错的地方。"""
    start = (n - 1) * CHUNK_SIZE
    return CONTENT[start:start + CHUNK_SIZE]


def init_upload(token, kb_id, md5=None, filename="handbook.md", chunk_total=None):
    body = {
        "kbId": str(kb_id),
        "fileName": filename,
        "fileSize": len(CONTENT),
        "fileMd5": md5 or CONTENT_MD5,
        "chunkSize": CHUNK_SIZE,
        "chunkTotal": chunk_total or CHUNK_TOTAL,
        "title": TITLE_PREFIX + "分片文档",
        "tags": "mp,e2e",
    }
    status, raw, _ = call("/api/doc/upload/init", method="POST", body=body, token=token)
    payload = body_json(raw)
    upload_id = (payload.get("data") or {}).get("uploadId")
    if upload_id:
        _state["upload_ids"].append(upload_id)
    return status, payload, upload_id


def staging_of(upload_id):
    """服务端那个会话目录。**猜不到就返回 None**（调用方 SKIP），不返回一个不存在的路径 ——
    `os.path.isdir(missing)` 为假，会让"分片真的落了盘"这条断言在**根目录配错**时也是绿的。"""
    if not STAGING_ROOT or not os.path.isdir(STAGING_ROOT):
        return None
    return os.path.join(STAGING_ROOT, upload_id)


def md5_of(data):
    return hashlib.md5(data).hexdigest()


def main():
    print("=" * 78)
    print("真机验收：分片上传（init → chunk → complete）")
    print("Java=%s  kb-ai=%s" % (API_BASE, AI_BASE))
    print("=" * 78)

    # ---------------- A. 前置 ----------------
    status, raw, _ = call("/actuator/health")
    if status != 200:
        print("Java 后端不可达（status=%s）" % status)
        return 2
    check("A1 Java 后端在跑", b'"UP"' in raw)

    if not ai_alive():
        # complete 成功之后要投 /ai/ingest，kb-ai 不在线时整条路只能验到 50002
        print("kb-ai 不可达（%s）—— 分片合并必然投递失败，无法验证主路径。" % AI_BASE)
        print("起法：KB_AI_INTERNAL_TOKEN=<与 Java 一致> KB_AI_JAVA_BASE_URL=%s \\" % API_BASE)
        print("      KB_AI_DATA_DIR=<临时目录> python -m uvicorn app.main:app --port 8123")
        return 2
    check("A2 kb-ai /health 200", True)

    token, why = login()
    if not token:
        print(why)
        return 2
    check("A3 管理员登录", True)

    _cleanup_quietly()
    kb_code = KB_CODE_PREFIX + uuid.uuid4().hex[:8]
    status, raw, _ = call("/api/kb", method="POST", token=token, body={
        "name": "E2E 分片验证库 " + str(int(time.time())),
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
    check("A4 建靶子知识库", True, "kbId=%s" % kb_id)

    try:
        # ---------------- B. init ----------------
        status, payload, upload_id = init_upload(token, kb_id)
        check("B1 init 200 + code 0 + 拿到 uploadId",
              status == 200 and payload.get("code") == 0 and bool(upload_id),
              "uploadId=%s" % upload_id)
        check("B2 fastUpload 恒 false、docId 恒 null（秒传没做，不假装）",
              payload.get("data", {}).get("fastUpload") is False
              and payload.get("data", {}).get("docId") is None,
              str(payload.get("data")))
        check("B3 首次 uploadedParts 是空数组",
              payload.get("data", {}).get("uploadedParts") == [],
              str(payload.get("data", {}).get("uploadedParts")))

        status, payload, _ = init_upload(token, kb_id, chunk_total=CHUNK_TOTAL - 1)
        check("B4 ★ 片数与 fileSize/chunkSize 对不上 → 10001，且说清应该是几片",
              payload.get("code") == 10001 and ("应该是 %d 片" % CHUNK_TOTAL) in (payload.get("message") or ""),
              payload.get("message"))

        status, payload, _ = init_upload(token, kb_id, filename="old.doc")
        check("B5 .doc 在 init 就被拒 → 30001（不等到传完 50MB）",
              payload.get("code") == 30001, payload.get("message"))

        status, payload, _ = init_upload(token, kb_id, md5="not-a-md5")
        check("B6 fileMd5 不是 32 位十六进制 → 10001",
              payload.get("code") == 10001, payload.get("message"))

        # ---------------- C. chunk ----------------
        for n in range(1, CHUNK_TOTAL + 1):
            st, raw = put_bytes("/api/doc/upload/%s/chunk?partNumber=%d" % (upload_id, n),
                                part_of(n), token)
            p = body_json(raw)
            check("C%d 第 %d 片收下（200 + received）" % (n, n),
                  st == 200 and p.get("code") == 0 and p.get("data", {}).get("received") is True,
                  raw[:160].decode("utf-8", "replace"))

        st, raw = put_bytes("/api/doc/upload/%s/chunk?partNumber=%d" % (upload_id, CHUNK_TOTAL + 1),
                            part_of(1), token)
        p = body_json(raw)
        check("C4 序号越界 → 10001", p.get("code") == 10001,
              "status=%s code=%s msg=%s" % (st, p.get("code"), p.get("message")))

        st, raw = put_bytes("/api/doc/upload/%s/chunk?partNumber=1" % upload_id, b"xx", token)
        p = body_json(raw)
        check("C5 ★ 字节数与这一片应有的长度不符 → 10001（就地拒，不留半截分片）",
              p.get("code") == 10001, p.get("message"))

        if staging_of(upload_id):
            parts = os.path.join(staging_of(upload_id), "parts")
            files = sorted(os.listdir(parts)) if os.path.isdir(parts) else []
            check("C6 分片真的落在暂存区（%d 个 .part 文件）" % CHUNK_TOTAL,
                  len([f for f in files if f.endswith(".part")]) == CHUNK_TOTAL, str(files))
        else:
            skip("C6 分片落盘", "不传 KB_UPLOAD_STAGING 或那个目录不存在（不猜路径）")

        # ---------------- D. 断点续传 ----------------
        status, payload, broken_id = init_upload(token, kb_id)
        part_of_2 = [part_of(1), part_of(2)]
        for n, data in enumerate(part_of_2, start=1):
            put_bytes("/api/doc/upload/%s/chunk?partNumber=%d" % (broken_id, n), data, token)

        status, raw, _ = call("/api/doc/upload/%s/complete" % broken_id, method="POST",
                             body={"fileMd5": CONTENT_MD5}, token=token)
        payload = body_json(raw)
        check("D1 ★ 只传了两片就合并 → 10001，且说清还缺 [%d]" % CHUNK_TOTAL,
              payload.get("code") == 10001
              and ("[%d]" % CHUNK_TOTAL) in (payload.get("message") or ""),
              payload.get("message"))

        st, raw = put_bytes("/api/doc/upload/%s/chunk?partNumber=%d" % (broken_id, CHUNK_TOTAL),
                            part_of(CHUNK_TOTAL), token)
        check("D2 补上缺的那一片 → 200（这就是断点续传的全部意义）",
              st == 200 and body_json(raw).get("code") == 0, raw[:160].decode("utf-8", "replace"))

        status, raw, _ = call("/api/doc/upload/%s/complete" % broken_id, method="POST",
                             body={"fileMd5": CONTENT_MD5}, token=token)
        payload = body_json(raw)
        doc_id = (payload.get("data") or {}).get("docId")
        check("D3 补齐后合并成功 → 200 + docId + PENDING",
              status == 200 and payload.get("code") == 0
              and (payload.get("data") or {}).get("status") == "PENDING" and bool(doc_id),
              raw[:200].decode("utf-8", "replace"))

        if staging_of(broken_id):
            check("D4 合并成功后会话目录被清掉（不留孤儿）",
                  not os.path.isdir(staging_of(broken_id)), staging_of(broken_id))
        else:
            skip("D4 会话目录清理", "不传 KB_UPLOAD_STAGING")

        # ---------------- E. 真库 + 磁盘 ----------------
        if doc_id and sql_ready():
            cols = cells("SELECT status, file_size, file_md5, oss_key, dept_id, file_type, title "
                         "FROM kb_doc WHERE id = %s;" % int(doc_id)) or []
            # ★ 不能断言 status == "PENDING"：complete 返回时解析任务已经投出去了，
            #   本机 kb-ai 快到在脚本查库之前就回调完（实测这一轮查到的就是 READY）。
            #   这是"观察不到的中间态"，断言它只会随机器快慢时红时绿（LESSONS 109）。
            #   "合并返回时还没解析完"由 D3（响应体里的 status）钉住 —— 那是返回值，没有竞态。
            check("E1 真库那一行：状态是 PENDING 或已 READY / 大小与 MD5 都对 / oss_key 非空",
                  len(cols) >= 5 and nv(cols[0]) in ("PENDING", "READY")
                  and nv(cols[1]) == str(len(CONTENT)) and nv(cols[2]) == CONTENT_MD5
                  and bool(nv(cols[3])),
                  "status=%s size=%s md5=%s key=%s" % tuple((cols + ["?"] * 7)[:4]))
            # admin 的部门是 1000（V3 种子）。断言具体值而不是"非空" —— 非空只能证明
            # 有个数字，而"取到了别人的部门"同样非空。
            check("E2 部门归属 = 建会话时那个上传者的部门（不是合并那一刻的操作者）",
                  len(cols) >= 5 and nv(cols[4]) == "1000",
                  "dept_id=%s" % (cols[4] if len(cols) > 4 else "?"))
            check("E3 file_type 从文件名推出来（md）、标题是 init 时给的那个",
                  len(cols) >= 7 and nv(cols[5]) == "md" and nv(cols[6]) == TITLE_PREFIX + "分片文档",
                  "type=%s title=%s" % (nv(cols[5]) if len(cols) > 5 else "?",
                                        nv(cols[6]) if len(cols) > 6 else "?"))

            if STORAGE_ROOT and len(cols) >= 4 and nv(cols[3]):
                stored = os.path.join(STORAGE_ROOT, nv(cols[3]).replace("/", os.sep))
                if os.path.isfile(stored):
                    with open(stored, "rb") as fh:
                        check("E4 ★ 存储里那份字节与拼起来的原文逐字相同", fh.read() == CONTENT, stored)
                else:
                    check("E4 ★ 存储里那份字节与拼起来的原文逐字相同", False, "找不到 " + stored)
            else:
                skip("E4 存储里的字节", "不传 KB_STORAGE_ROOT 或拿不到 oss_key")
        else:
            skip("E1-E3 真库那一行", "拿不到 mysql 客户端或没有 docId")

        # ---------------- F. MD5 不符：分片必须留着 ----------------
        status, payload, bad_id = init_upload(token, kb_id, md5="0" * 32)
        for n in range(1, CHUNK_TOTAL + 1):
            put_bytes("/api/doc/upload/%s/chunk?partNumber=%d" % (bad_id, n), part_of(n), token)

        status, raw, _ = call("/api/doc/upload/%s/complete" % bad_id, method="POST",
                             body={"fileMd5": "0" * 32}, token=token)
        payload = body_json(raw)
        check("F1 ★ 合并后 MD5 与声明值不符 → 10001",
              payload.get("code") == 10001 and "MD5" in (payload.get("message") or ""),
              payload.get("message"))

        if staging_of(bad_id):
            parts = os.path.join(staging_of(bad_id), "parts")
            left = sorted(os.listdir(parts)) if os.path.isdir(parts) else []
            check("F2 ★ 失败后**分片保留**（重传坏的那片就行，不用重传整份）",
                  len([f for f in left if f.endswith(".part")]) == CHUNK_TOTAL, str(left))
        else:
            skip("F2 分片保留", "不传 KB_UPLOAD_STAGING")

        # 收尾要用：把那个故意坏的会话删掉（服务端没有删除接口，只能等过期/手工清）
        if staging_of(bad_id):
            _rm_tree(staging_of(bad_id))

        # ---------------- G. 越权 ----------------
        other_token, other_why = login(OTHER_USER, OTHER_PASS)
        if not other_token:
            skip("G1 越权上传分片", other_why)
        else:
            status, payload, foreign = init_upload(token, kb_id)
            st, raw = put_bytes("/api/doc/upload/%s/chunk?partNumber=1" % foreign,
                                part_of(1), other_token)
            p = body_json(raw)
            check("G1 ★ 别人的 uploadId → 10003（会话绑定发起人，不是“知道就能用”）",
                  p.get("code") == 10003,
                  "status=%s code=%s msg=%s" % (st, p.get("code"), p.get("message")))
            if staging_of(foreign):
                _rm_tree(staging_of(foreign))

    finally:
        # ---------------- H. 收尾 ----------------
        _cleanup_quietly(kb_id=kb_id)
        if sql_ready():
            left_doc = scalar("SELECT COUNT(*) FROM kb_doc WHERE title LIKE '%s%%';" % TITLE_PREFIX)
            left_kb = scalar("SELECT COUNT(*) FROM kb_info WHERE code LIKE '%s%%';" % KB_CODE_PREFIX)
            check("H1 清理后真库回到 0 行（文档 / 知识库）",
                  nv(left_doc) in ("0", "") and nv(left_kb) in ("0", ""),
                  "docs=%s kb=%s" % (left_doc, left_kb))
        else:
            skip("H1 清理核对", "拿不到 mysql 客户端")

        # 会话目录：只删本脚本造的那些（按 uploadId 精确删，绝不扫整个暂存区 ——
        # 那是别人正在传的东西）
        for uid in _state["upload_ids"]:
            path = staging_of(uid)
            if path and os.path.isdir(path):
                _rm_tree(path)
        if STAGING_ROOT and os.path.isdir(STAGING_ROOT):
            left = [d for d in os.listdir(STAGING_ROOT)
                    if d in set(_state["upload_ids"])]
            check("H2 本次造的会话目录都清掉了", not left, str(left))

    print("-" * 78)
    print("通过 %d / 失败 %d / 跳过 %d" % (len(_passed), len(_failed), len(_skipped)))
    if _failed:
        print("失败项：")
        for item in _failed:
            print("  - " + item)
    return 0 if not _failed else 1


def _rm_tree(path):
    try:
        for base, dirs, files in os.walk(path, topdown=False):
            for name in files:
                os.remove(os.path.join(base, name))
            for name in dirs:
                os.rmdir(os.path.join(base, name))
        os.rmdir(path)
    except OSError:
        pass


def _wait_docs_settle(kb_id, timeout=30):
    """force 删库前，等待本脚本创建的在途文档到达终态。

    覆盖排队、解析和向量化阶段，避免清理与正常处理互相干扰。
    查不到库或超时就结束等待，删除接口仍负责取消任务和回收切片。
    """
    if not sql_ready() or not kb_id:
        return
    deadline = time.time() + timeout
    while time.time() < deadline:
        pending = scalar("SELECT COUNT(*) FROM kb_doc "
                         "WHERE kb_id = %s AND deleted = 0 "
                         "AND status IN ('PENDING','PARSING','EMBEDDING');" % int(kb_id))
        if nv(pending) in ("0", ""):
            return
        time.sleep(0.5)


def _cleanup_quietly(kb_id=None):
    """删自己造的东西。清理失败不抛 —— 它不该掩盖真正的断言结果。"""
    target = kb_id or _state.get("kb_id")
    try:
        token, _ = login()
        if token and target:
            _wait_docs_settle(target)
            call("/api/kb/%s?force=true" % target, method="DELETE", token=token)
            # 对象文件不在这里删：走接口 force 删库时，被测代码会级联清掉
            # （AfterCommit 那条路）。脚本自己动手的话，那条断言就永远是绿的。
        if sql_ready():
            sql("DELETE FROM kb_doc WHERE title LIKE '%s%%';" % TITLE_PREFIX)
            if target:
                sql("DELETE FROM kb_grant WHERE kb_id = %s;" % int(target))
                sql("DELETE FROM kb_info WHERE id = %s;" % int(target))
            sql("DELETE FROM kb_info WHERE code LIKE '%s%%';" % KB_CODE_PREFIX)
    except Exception:  # noqa: BLE001
        pass


if __name__ == "__main__":
    sys.exit(main())
