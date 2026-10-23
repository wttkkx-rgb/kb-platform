#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 demo/docs/ 下四份文档导进知识库 —— 或者只告诉你怎么手动点进去。

默认是**导览模式**：不连服务、不改任何数据，只列出四份文档各自适合问什么，
以及界面上该点哪几步。这对应「我自己来走一遍放进去」。

    python demo/import_demo.py

加 `--run` 才真的导入：

    python demo/import_demo.py --run

清理（按 code 前缀找回那个演示库再删，import 出来的库也用它收尾）：

    python demo/import_demo.py --clean

环境变量

    KB_APP           Java 后端，默认 http://127.0.0.1:8081
    KB_ADMIN_USER    默认 admin
    KB_ADMIN_PASS    默认 admin123456

为什么要有一个导入脚本，而不是让用户点四遍：
    上传 → 等解析 → 等回调 → READY 这条链路里，最容易被误判成故障的是"文档一直
    PENDING"。它多数情况下只是还在排队（qwen3 冷启动 + 首次加载 bm25 词典能到十几秒）。
    脚本把轮询和状态流转打出来，看一眼就知道是"慢"还是"卡住"。

为什么默认不真导入：
    库是空的这件事本身就是演示的一部分 —— 你打开界面时它应该是空的，然后你自己
    建库、拖文件、等 READY、问一句、点开引用。脚本在这里只当说明书。
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
DOCS_DIR = os.path.join(HERE, "docs")

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("KB_ADMIN_PASS", "admin123456")

#: 演示库的固定 code。用它找回已有的演示库（雪花 id 事后认不出来）。
KB_CODE = "demo-policy"
KB_NAME = "公司制度库（演示）"

#: 切片参数比默认值小一档：制度类文档一节只有一两百字，
#: 400 字一片能保证"一片 ≈ 一节"，引用点开就是那一节，而不是半篇文档。
CHUNK_SIZE = 400
CHUNK_OVERLAP = 60

#: 本机注入了 HTTP_PROXY=http://127.0.0.1:10774，走代理打回环地址会得到假 502。
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

#: 每份文档配一个"照着念就能验"的问题。**这几个问题都是文档里真能查到答案的**，
#: 用来确认检索链路是通的；第 5 个是故意问不到的，用来看拒答。
DOCS = [
    {
        "file": "01-员工手册.md",
        "title": "员工手册（2026 版）",
        "tags": "制度,人事",
        "ask": "公司年假有几天？怎么算的？",
        "point": "答案是 5 / 7 / 10 天三档，看累计工龄。正确的引用应落在「第三章 休假 > 3.1 年假」",
    },
    {
        "file": "02-差旅与报销制度.md",
        "title": "差旅与报销制度（2026 版）",
        "tags": "制度,财务",
        "ask": "去上海出差住酒店，一晚最多能报多少钱？",
        "point": "答案要能说出「一线城市」那一档的上限，并提到超标自理",
    },
    {
        "file": "03-信息安全规范.md",
        "title": "信息安全规范（2026 版）",
        "tags": "制度,安全",
        "ask": "办公账号的密码多久必须换一次？",
        "point": "90 天 + 12 位 + 不能与前三次重复，三个数都在同一节里",
    },
    {
        "file": "04-知识库平台需求说明.md",
        "title": "知识库平台需求说明（一期）",
        "tags": "产品,验收",
        "ask": "一期验收要求的检索命中率是多少？",
        "point": "这份文档是「问题本身就在库里」的靶子：问它的指标，答案必须是文档里那几个百分比，不能凭常识编",
    },
]

#: 故意问不到的问题 —— 演示拒答用（四份文档里都没有股票相关信息）。
NO_ANSWER_ASK = "公司的股票代码是多少？"


# ---------------------------------------------------------------- 两个模式

def guide():
    print("=" * 72)
    print("演示数据导览（没有连接任何服务，也没有写入任何数据）")
    print("=" * 72)
    print("四份文档在：%s" % DOCS_DIR)
    print()
    for index, item in enumerate(DOCS, start=1):
        path = os.path.join(DOCS_DIR, item["file"])
        size = os.path.getsize(path) if os.path.exists(path) else -1
        print("%d. %s  (%d 字节)" % (index, item["file"], size))
        print("   标题：%s" % item["title"])
        print("   可以问：%s" % item["ask"])
        print("   看点：%s" % item["point"])
        print()
    print("再问一句：「%s」" % NO_ANSWER_ASK)
    print("   四份文档里都没有股票信息 —— 这里看的是**拒答**，不是答案。")
    print()
    print("-" * 72)
    print("自己走一遍（界面上点）")
    print("-" * 72)
    print("0) 先起服务：仓库根目录双击 start-all.cmd（Java + 前端）")
    print("   kb-ai 要单独起（cd kb-ai 之后）：")
    print("     python -m uvicorn app.main:app --host 127.0.0.1 --port 8123")
    print("   起 Java 时**必须**显式指出 kb-ai 的地址，否则它会去找 8000：")
    print("     java -jar kb-java.jar --kb.ai.base-url=http://127.0.0.1:8123 \\")
    print("          --kb.storage.root=F:/AllBigProject/kb-platform/kb-ai/data/storage")
    print()
    print("1) 浏览器打开 http://localhost:5173 ，用 %s / %s 登录" % (ADMIN_USER, ADMIN_PASS))
    print("2) 知识库页 → 新建：名称「%s」，可见性「私有」" % KB_NAME)
    print("   （切片长度填 %d、重叠 %d —— 一节一片，引用才点得准）" % (CHUNK_SIZE, CHUNK_OVERLAP))
    print("3) 进这个库 → 上传文档，把 docs 下四个 .md 依次拖进去")
    print("4) 等列表里状态从 PENDING 变成 READY（首次会慢，十几秒到半分钟都正常）")
    print("5) 打开「问答」，选中这个库，问上面那四个问题之一")
    print("   ★ 关键动作：点开答案下面的引用 [1]，看它跳到的**章节**对不对")
    print()
    print("或者一条命令导进去（会真的写库）：")
    print("   python demo/import_demo.py --run")
    print()
    print("导完想清干净：")
    print("   python demo/import_demo.py --clean")
    return 0


def do_import():
    token, why = login()
    if not token:
        print("!! " + why)
        return 2
    print("已登录：%s" % ADMIN_USER)

    kb_id = find_or_create_kb(token)
    if kb_id is None:
        return 2
    print("演示库：id=%s name=%s code=%s" % (kb_id, KB_NAME, KB_CODE))
    print()

    failed = 0
    for item in DOCS:
        path = os.path.join(DOCS_DIR, item["file"])
        if not os.path.exists(path):
            print("!! 缺文件：%s" % path)
            failed += 1
            continue
        with open(path, "rb") as handle:
            content = handle.read()
        payload, content_type = multipart(
            {"kbId": str(kb_id), "title": item["title"], "tags": item["tags"]},
            "file", item["file"], content,
        )
        status, raw, _ = call_raw(
            "/api/doc/upload", method="POST", data=payload,
            token=token, content_type_override=content_type,
        )
        body = body_json(raw)
        data = body.get("data") or {}
        doc_id = data.get("docId")
        if status != 200 or body.get("code") != 0 or not doc_id:
            print("!! 上传失败 %s  status=%s body=%s"
                  % (item["file"], status, raw[:200].decode("utf-8", "replace")))
            failed += 1
            continue
        print("上传 %-26s docId=%s  %d 字节" % (item["file"], doc_id, len(content)))
        final, detail = wait_ready(token, doc_id)
        print("   -> %s%s" % (final, ("  " + detail) if detail else ""))
        if final != "READY":
            failed += 1

    print()
    if failed:
        print("有 %d 份没到 READY，先看上面的状态；库我留着没删，方便你进界面查。" % failed)
        return 1
    print("四份都 READY 了。现在打开 http://localhost:5173 「问答」页，选中「%s」，试：" % KB_NAME)
    for item in DOCS:
        print("   - %s" % item["ask"])
    print("   - %s   （这一句应该被拒答）" % NO_ANSWER_ASK)
    return 0


def do_clean():
    token, why = login()
    if not token:
        print("!! " + why)
        return 2
    kb_id = find_kb(token)
    if kb_id is None:
        print("没找到 code=%s 的演示库，不用清。" % KB_CODE)
        return 0
    status, raw, _ = call(
        "/api/kb/%s?force=true" % kb_id, method="DELETE", token=token)
    body = body_json(raw)
    if status == 200 and body.get("code") == 0:
        print("已删除演示库 id=%s（连对象文件与 kb-ai 的切片一起清）" % kb_id)
        return 0
    print("!! 删除失败 status=%s body=%s" % (status, raw[:300].decode("utf-8", "replace")))
    return 1


# ---------------------------------------------------------------- HTTP

def call(path, method="GET", body=None, token=None, timeout=30):
    headers = {}
    payload = None
    if token:
        headers["Authorization"] = "Bearer " + token
    if body is not None:
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    return _send(path, method, payload, headers, timeout)


def call_raw(path, method="POST", data=None, token=None, headers=None,
             content_type_override=None, timeout=120):
    merged = dict(headers or {})
    if token:
        merged["Authorization"] = "Bearer " + token
    if content_type_override:
        merged["Content-Type"] = content_type_override
    return _send(path, method, data, merged, timeout)


def _send(path, method, payload, headers, timeout):
    request = urllib.request.Request(
        API_BASE + path, data=payload, method=method, headers=headers)
    try:
        with _OPENER.open(request, timeout=timeout) as response:
            return response.status, response.read(), dict(response.headers)
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read(), dict(exc.headers or {})
    except urllib.error.URLError as exc:
        # 连不上和"服务回了错"必须分开说：前者是没起服务，后者是逻辑问题。
        print("!! 连不上 %s（%s）—— Java 起了吗？" % (API_BASE, exc.reason))
        raise SystemExit(2)


def multipart(fields, file_field, file_name, content):
    """手拼 multipart。不引 requests —— 这脚本要能在裸 python 上跑。"""
    boundary = "----kbdemo" + uuid.uuid4().hex
    parts = []
    for key, value in fields.items():
        parts.append(("--" + boundary + "\r\n").encode())
        parts.append(('Content-Disposition: form-data; name="%s"\r\n\r\n' % key).encode("utf-8"))
        parts.append(str(value).encode("utf-8"))
        parts.append(b"\r\n")
    parts.append(("--" + boundary + "\r\n").encode())
    parts.append(('Content-Disposition: form-data; name="%s"; filename="%s"\r\n'
                  % (file_field, file_name)).encode("utf-8"))
    parts.append(b"Content-Type: application/octet-stream\r\n\r\n")
    parts.append(content)
    parts.append(b"\r\n")
    parts.append(("--" + boundary + "--\r\n").encode())
    return b"".join(parts), "multipart/form-data; boundary=" + boundary


def body_json(raw):
    try:
        return json.loads(raw.decode("utf-8"))
    except Exception:  # noqa: BLE001  非 JSON（比如 nginx 的 HTML 错误页）就是空
        return {}


def login():
    status, raw, _ = call("/api/auth/login", method="POST",
                          body={"username": ADMIN_USER, "password": ADMIN_PASS})
    if status != 200:
        return None, "登录失败 status=%s body=%s" % (
            status, raw[:200].decode("utf-8", "replace"))
    token = (body_json(raw).get("data") or {}).get("token")
    if not token:
        return None, "登录 200 但没拿到 token：%s" % raw[:200].decode("utf-8", "replace")
    return token, ""


# ---------------------------------------------------------------- 库与状态

def find_kb(token):
    """按 code 找回演示库。返回 id 或 None。"""
    status, raw, _ = call("/api/kb?pageNum=1&pageSize=100", token=token)
    if status != 200:
        return None
    for row in (body_json(raw).get("data") or {}).get("list") or []:
        if row.get("code") == KB_CODE:
            return row.get("id")
    return None


def find_or_create_kb(token):
    existing = find_kb(token)
    if existing is not None:
        print("演示库已存在（id=%s），复用它，不重复建" % existing)
        return existing
    status, raw, _ = call("/api/kb", method="POST", token=token, body={
        "name": KB_NAME,
        "code": KB_CODE,
        "visibility": "PRIVATE",
        "chunkSize": CHUNK_SIZE,
        "chunkOverlap": CHUNK_OVERLAP,
    })
    body = body_json(raw)
    data = body.get("data")
    kb_id = data.get("id") if isinstance(data, dict) else data
    if status != 200 or body.get("code") != 0 or kb_id is None:
        print("!! 建库失败 status=%s body=%s" % (status, raw[:300].decode("utf-8", "replace")))
        return None
    return kb_id


def wait_ready(token, doc_id, timeout=180):
    """轮询到终态。返回 (状态, 说明)。

    `PENDING` 不是故障，`PARSING` / `EMBEDDING` 也不是 —— 只有 FAILED 是。
    把中间态打出来是为了区分"还在跑"和"卡住了"。
    """
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        status, raw, _ = call("/api/doc/%s/status" % doc_id, token=token)
        data = body_json(raw).get("data") or {}
        current = data.get("status")
        if current and current != last:
            print("      状态 %s" % current)
            last = current
        if current in ("READY", "FAILED"):
            return current, "chunkCount=%s" % data.get("chunkCount")
        time.sleep(1.0)
    return "TIMEOUT(%ss)" % timeout, "还在 %s" % (last or "未知")


def main(argv):
    if "--clean" in argv:
        return do_clean()
    if "--run" in argv:
        return do_import()
    if argv and argv[0] not in ("-h", "--help"):
        print("不认识的参数：%s" % " ".join(argv))
        print("用法：python demo/import_demo.py [--run | --clean]")
        return 2
    return guide()


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
