#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：「我的 AI 设置」（/api/user/ai-config）跑在**真 MySQL** 上时是什么行为。

为什么单开一个脚本：
    它的靶子是 `user_ai_config` 这一张表，与 kb / doc / chat 三个脚本的靶子完全不重叠
    （唯一一张**没有 deleted 列**的业务表）。而且它验的主要是"密文怎么落库、时间戳怎么动"，
    这两件事在 H2 上验不了 —— H2 里 api_key_cipher 只是普通 VARCHAR、updated_at 也没有
    ON UPDATE。塞进任何现有脚本都会让那边"表回到 0 行"的收尾断言变得没法维持。

它验证的七组事情

    A. 迁移真的落地了：flyway 版本 = 5、9 列、`api_key_cipher` 宽度 = 1024、
       **没有 deleted 列**（刻意的）、idx_user 索引在
       —— 这几条 H2 全验不了（schema-kbdemo.sql 是按最终形态直接建表、不走 Flyway，
       而且 H2 不接受 MySQL 的 `KEY name (col)` 语法）
    B. ★ 密文落库：不是明文、长度 = 12(IV)+明文+16(标签) 的 base64、
       同一把 Key 存两次得到**两段不同的密文**（IV 随机）
    C. ★ `updated_at` 真的被推前 —— **本脚本存在的主要理由**。
       updateRow() 走的是 LambdaUpdateWrapper、SET 里刻意不含 updated_at，
       靠 MySQL 的 ON UPDATE CURRENT_TIMESTAMP(3) 自己填。H2 对 ON UPDATE 的支持与
       MySQL 不一致，所以这一条只能在真库上验。
       反过来还要验：**一行所有列都没变时它不该动**（MySQL 的规则是"有别的列真的变了才更新"）
    D. 归属：两个用户各一行、互不干扰；管理员读不到别人的
    E. 解密链路：拿库里那份密文去探测时，上游收到的 Authorization 就是**最初那把明文**
       （H2 那套验的是同一个逻辑，这里多一层"真库读出来的是不是同一串"）
    F. 错误码：上游 401 → 40004、404/302 → 40005、500 → 40002、没配 → 40006；
       且上游原文里回显的明文 Key 会被打码（响应体里搜不到完整 Key）
    G. 清空 Key：只清凭据、保留地址与模型、幂等

环境变量
    KB_APP      后端直连地址，默认 http://127.0.0.1:8081
    KB_DB_*     见 lib/sqlcli.py

依赖：本机 MySQL + 后端进程 + 一个**本地**上游桩（脚本自己起，不打公网）。
**会动数据库，但自建自清**：靶子行的 user_id 取自 sys_user 里的真实账号
（admin / zhangsan / lisi），跑完按 user_id DELETE 并核对真的没了。
"""
import json
import os
import sys

if __name__ == "__main__":
    print("RETIRED: personal AI configuration verification is disabled. "
          "Use PlatformAiConfigWebTest and ChatStreamApiWebTest (isolated H2). "
          "No service or database was accessed.")
    raise SystemExit(2)

# [gbk-guard] 控制台 GBK 下 decode('utf-8','replace') 可能产出 U+FFFD，print 会抛 UnicodeEncodeError 打断脚本；errors='replace' 让它变 ?，断言不受影响。
try:
    sys.stdout.reconfigure(errors="replace")
except Exception:  # noqa: BLE001
    pass
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib.sqlcli import sql, sql_ready  # noqa: E402  （共用同一份 mysql 客户端）

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
PASSWORD = os.environ.get("KB_ADMIN_PASS", "admin123456")

PATH = "/api/user/ai-config"

# 两把形状正常的假 Key。够长（≥12）所以走"留前 3 后 4"那条打码分支。
KEY_A = "sk-real-machine-test-key-3f2a"
KEY_B = "sk-real-machine-second-key-9e8d"

# 【必须】本机注入了 HTTP_PROXY=http://127.0.0.1:10774，走代理打 127.0.0.1 会得到假 502。
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

_failed = []
_skipped = []
_passed = []


def check(name, ok, detail=""):
    if ok:
        _passed.append(name)
    else:
        _failed.append(name)
    print("%s %s%s" % ("PASS" if ok else "FAIL", name, ("  | " + detail) if detail else ""))
    return ok


def skip(name, why):
    _skipped.append(name)
    print("SKIP %s  | %s" % (name, why))


def cells(statement):
    """取一行的多列。

    ★ 不能用 lib.sqlcli.scalar()：它只回第一列，喂给它多列 SELECT 会**静默只回一格**。
    """
    lines = sql(statement)
    if not lines:
        return None
    return lines[0].split("\t")


def cell(statement):
    row = cells(statement)
    return row[0] if row else None


def call(path, method="GET", body=None, token=None, headers=None):
    """返回 (status, body_text, response_headers)。非 2xx 不抛异常 —— 要断言的就是状态码。"""
    url = API_BASE + path
    payload = None
    hdrs = dict(headers or {})
    if token:
        hdrs["Authorization"] = "Bearer " + token
    if body is not None:
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=payload, method=method, headers=hdrs)
    try:
        with _OPENER.open(req, timeout=20) as resp:
            return resp.status, resp.read().decode("utf-8", "replace"), dict(resp.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace"), dict(e.headers)


def as_json(text):
    try:
        return json.loads(text)
    except Exception:  # noqa: BLE001
        return None


def data_of(text):
    return (as_json(text) or {}).get("data") or {}


def code_of(text):
    return (as_json(text) or {}).get("code")


def pair(status, raw):
    return "HTTP=%s code=%s" % (status, code_of(raw))


# ----------------------------------------------------------------------
# 本地上游桩
#
# 探测层要的是"拿我给的地址和凭据发一次 GET /models"。这件事的全部信息都在请求里，
# 所以一个 20 行的桩足够，而且**绝不能真去打公网** —— 那会让脚本依赖外网、
# 还会把测试用的假 Key 发到一个真实厂商的服务器上。
# ----------------------------------------------------------------------

class _StubHandler(BaseHTTPRequestHandler):
    state = {"mode": "ok", "key": KEY_A}
    seen = []

    def do_GET(self):  # noqa: N802  （BaseHTTPRequestHandler 要求的命名）
        _StubHandler.seen.append({
            "method": self.command,
            "path": self.path,
            "authorization": self.headers.get("Authorization"),
        })
        mode = _StubHandler.state["mode"]
        if mode == "ok":
            body = {"data": [{"id": "b-model"}, {"id": "a-model"}, {"id": "b-model"}]}
            self._send(200, body)
        elif mode == "empty":
            self._send(200, {"unexpected": "shape"})
        elif mode == "401":
            # 供应商的经典文案：把 Key 的前缀后缀回显出来
            self._send(401, {"error": {"message": "Incorrect API key provided: %s." %
                                                 _StubHandler.state["key"]}})
        elif mode == "302":
            self._send(302, None, extra={"Location": "https://real.example/v1/models"})
        else:
            self._send(int(mode), {"error": {"message": "stub " + mode}})

    def _send(self, status, payload, extra=None):
        raw = b"" if payload is None else json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json;charset=UTF-8")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        if raw:
            self.wfile.write(raw)

    def log_message(self, *args):  # 别把每个请求打到 stdout 上，淹掉断言
        pass


class Stub:
    def __init__(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), _StubHandler)
        self.server.daemon_threads = True
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @property
    def base_url(self):
        return "http://127.0.0.1:%d" % self.server.server_address[1]

    def mode(self, value, key=None):
        _StubHandler.state["mode"] = value
        if key is not None:
            _StubHandler.state["key"] = key
        return self

    def reset_seen(self):
        _StubHandler.seen = []

    @property
    def seen(self):
        return list(_StubHandler.seen)

    def last(self):
        return self.seen[-1] if self.seen else None

    def close(self):
        self.server.shutdown()
        self.server.server_close()


# ----------------------------------------------------------------------
# 库里的读取辅助
# ----------------------------------------------------------------------

def row_of(user_id):
    """(provider, base_url, chat_model, api_key_cipher, api_key_hint, updated_at)"""
    return cells("SELECT provider, base_url, chat_model, IFNULL(api_key_cipher,'<NULL>'),"
                 " IFNULL(api_key_hint,'<NULL>'), updated_at FROM user_ai_config"
                 " WHERE user_id = %d;" % user_id)


def updated_at_of(user_id):
    return cell("SELECT updated_at FROM user_ai_config WHERE user_id = %d;" % user_id)


def user_id_of(username):
    value = cell("SELECT id FROM sys_user WHERE username = '%s';" % username)
    return int(value) if value else None


# token 与 user_id 都是裸字符串，混起来编译器不会拦 —— 第一版就在这上面连栽两次
# （`row_of(uid("zhangsan"))` 里那个 zhangsan 其实是 token，报错是
#  `%d format: a real number is required, not str`，位置离真正写错的地方 20 行）。
# 所以各组只拿 token（那才是它们唯一需要的东西），要查库就用 uid("zhangsan") 拿 id。
USER_IDS = {}


def uid(username):
    return USER_IDS[username]


def teardown(user_ids):
    sql("DELETE FROM user_ai_config WHERE user_id IN (%s);" % ",".join(str(i) for i in user_ids))


# ----------------------------------------------------------------------
# 各组
# ----------------------------------------------------------------------

def group_a_schema():
    """V5 迁移真的落地了没 —— 这几条 H2 一律验不了。"""
    version = cell("SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;")
    check("迁移：flyway 已跑到 V5（V5__create_user_ai_config.sql 已被应用）",
          bool(version) and str(version).strip().isdigit() and int(version) >= 5, "实际 %r" % version)

    cols = cell("SELECT COUNT(*) FROM information_schema.COLUMNS"
                " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_ai_config';")
    check("表结构：user_ai_config 有 9 列", cols == "9", "实际 %r" % cols)

    # 宽度这一条是给一次算错的教训钉的钉子：明文上限 512B + IV 12B + tag 16B = 540B，
    # base64 后 720 字符，原先写成 VARCHAR(512) 是不够的。
    width = cell("SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS"
                 " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_ai_config'"
                 " AND COLUMN_NAME = 'api_key_cipher';")
    check("表结构：api_key_cipher 宽度 = 1024（够放 512B 明文的密文 base64）",
          width == "1024", "实际 %r" % width)

    deleted = cell("SELECT COUNT(*) FROM information_schema.COLUMNS"
                   " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_ai_config'"
                   " AND COLUMN_NAME = 'deleted';")
    check("表结构：**没有** deleted 列（刻意如此 —— 这张表的清空语义是列置 NULL）",
          deleted == "0", "实际 %r" % deleted)

    idx = sql("SHOW INDEX FROM user_ai_config WHERE Key_name = 'idx_user';")
    check("索引：idx_user 在（user_id 是普通索引，**不是** UNIQUE —— 唯一性靠 selectOne 兜）",
          bool(idx), "实际 %r" % idx)


def group_b_cipher(zhangsan):
    """密文落库。"""
    st, raw, _ = call(PATH, method="PUT", token=zhangsan, body={
        "provider": "custom", "baseUrl": "https://api.real.example/v1",
        "chatModel": "m1", "apiKey": KEY_A})
    check("保存：200 / code=0", st == 200 and code_of(raw) == 0, pair(st, raw))

    row = row_of(uid("zhangsan"))
    cipher = row[3]
    check("★ 库里存的是密文：不等于明文、也不含明文片段",
          cipher not in ("<NULL>", KEY_A) and KEY_A not in cipher,
          "cipher=%s…" % cipher[:24])

    # 12 IV + 16 tag + 明文字节数，整体 base64
    expected = -(-(12 + 16 + len(KEY_A.encode("utf-8"))) // 3) * 4
    check("★ 密文长度 = base64(12(IV) + 明文 + 16(标签))",
          len(cipher) == expected, "实际 %d，期望 %d" % (len(cipher), expected))

    check("打码值：前 3 + 后 4", row[4] == "sk-****3f2a", "实际 %r" % row[4])

    # 同一把 Key 再存一次（同时改个模型名让这行真的变），密文必须不同 —— IV 是随机的
    st, raw, _ = call(PATH, method="PUT", token=zhangsan, body={
        "provider": "custom", "baseUrl": "https://api.real.example/v1",
        "chatModel": "m1b", "apiKey": KEY_A})
    cipher2 = row_of(uid("zhangsan"))[3]
    check("★ 同一把 Key 存两次得到两段不同的密文（IV 随机；相同 = 固定 IV = GCM 灾难性误用）",
          cipher2 != cipher and cipher2 != "<NULL>", "第一次 %s… 第二次 %s…" % (cipher[:16], cipher2[:16]))

    st, raw, _ = call(PATH, token=zhangsan)
    check("读接口：不回明文 Key，只回打码值",
          st == 200 and KEY_A not in raw and data_of(raw).get("apiKeyHint") == "sk-****3f2a",
          pair(st, raw))


def group_c_updated_at(zhangsan):
    """★ 本脚本存在的主要理由：MySQL 的 ON UPDATE 到底动没动这一列。"""
    before = updated_at_of(uid("zhangsan"))
    # 换一个模型名，保证这一行**真的有列变了** —— MySQL 的规则是
    # "有别的列的值真的变了才更新 auto-update 列"，只发一条值相同的 UPDATE 是不动的。
    time.sleep(0.05)
    call(PATH, method="PUT", token=zhangsan, body={
        "provider": "custom", "baseUrl": "https://api.real.example/v1",
        "chatModel": "m-changed", "apiKey": None})
    after = updated_at_of(uid("zhangsan"))

    check("★ updated_at 被真的推前了（SET 里不含它 → 靠 MySQL 的 ON UPDATE 填）",
          before is not None and after is not None and after > before,
          "%s → %s" % (before, after))

    check("顺带：确认那次 UPDATE 真的改了模型名（否则上一条可能是别的分支碰的）",
          row_of(uid("zhangsan"))[2] == "m-changed", "actual=%r" % row_of(uid("zhangsan"))[2])

    # 反过来：整行所有列都没变时，它**不该**动。这是 MySQL 的既定语义
    # （"任何**别的**列的值改变时才更新"），也是我们这套写法能成立的前提之一 ——
    # 如果这里动了，说明有人把 updated_at 显式写进了 SET 子句。
    time.sleep(0.05)
    call(PATH, method="PUT", token=zhangsan, body={
        "provider": "custom", "baseUrl": "https://api.real.example/v1",
        "chatModel": "m-changed", "apiKey": None})
    after_noop = updated_at_of(uid("zhangsan"))
    check("对照：一行所有列都没变时 updated_at **不动**（有别的列真的变了才更新）",
          after_noop == after, "%s → %s" % (after, after_noop))


def group_d_ownership(zhangsan, lisi, admin, zhangsan_id, lisi_id):
    """归属：各是各的，管理员也没有特权。"""
    rows = sql("SELECT user_id FROM user_ai_config ORDER BY user_id;")
    check("归属：库里只有 zhangsan 那一行（保存不会给别人建行）",
          rows == [str(zhangsan_id)], "实际 %r" % rows)

    st, raw, _ = call(PATH, method="PUT", token=lisi, body={
        "provider": "custom", "baseUrl": "https://api.lisi.example/v1",
        "chatModel": "lisi-model", "apiKey": KEY_B})
    check("李四保存自己的那份：200 / code=0", st == 200 and code_of(raw) == 0, pair(st, raw))

    st, raw, _ = call(PATH, token=zhangsan)
    mine = data_of(raw)
    check("★ 两人各一行、互不干扰（张三看到的还是自己的地址）",
          mine.get("baseUrl") == "https://api.real.example/v1" and mine.get("chatModel") == "m-changed",
          pair(st, raw))

    # 请求体里塞 userId 也没用：接口连入参都没有，归属一律取 UserContext
    st, raw, _ = call(PATH, method="PUT", token=zhangsan, body={
        "userId": lisi_id, "provider": "custom",
        "baseUrl": "https://api.real.example/v2", "chatModel": "m-v2", "apiKey": None})
    still_lisi = row_of(lisi_id)
    check("★ 请求体里带 userId 改不了别人（归属来自 token，不从请求体取）",
          st == 200 and still_lisi[1] == "https://api.lisi.example/v1",
          "lisi base_url=%r" % still_lisi[1])

    st, raw, _ = call(PATH, token=admin)
    check("★ 管理员读自己的那份是空的：他看不到别人的 Key（刻意的缺口，不是待办）",
          st == 200 and not data_of(raw).get("provider")
          and data_of(raw).get("hasApiKey") is False, pair(st, raw))

    return lisi_id


def group_e_probe(stub, zhangsan):
    """探测：解密链路 + 模型列表 + 不落库。"""
    stub.reset_seen()
    stub.mode("ok")

    # 先把地址改成桩的地址，并且保留 KEY_A（不带 apiKey = 不改）
    call(PATH, method="PUT", token=zhangsan, body={
        "provider": "custom", "baseUrl": stub.base_url, "chatModel": "m-stub"})
    before_row = row_of(uid("zhangsan"))

    st, raw, _ = call(PATH + "/test", method="POST", token=zhangsan, body={})
    models = data_of(raw).get("models") or []
    check("★ 不带请求体直接测 → 用库里那份；密文解出来就是最初那把明文",
          st == 200 and code_of(raw) == 0 and stub.last()
          and stub.last()["authorization"] == "Bearer " + KEY_A,
          "%s | 上游收到 %r" % (pair(st, raw), stub.last()))
    check("模型列表去重保序（上游把 b-model 列了两遍）", models == ["b-model", "a-model"],
          "实际 %r" % models)
    check("探测路径是 GET /models", stub.last() and stub.last()["path"] == "/models",
          "实际 %r" % (stub.last() or {}).get("path"))
    check("探测不写库（地址与密文都没变）", row_of(uid("zhangsan")) == before_row,
          "%r → %r" % (before_row, row_of(uid("zhangsan"))))

    # 先测再存：请求体里带一把没存过的 Key，用它去打
    st, raw, _ = call(PATH + "/test", method="POST", token=zhangsan,
                      body={"baseUrl": stub.base_url, "apiKey": KEY_B})
    check("★ 先测再存：请求体里的 Key 覆盖库里的（用户还没保存就能先确认能不能用）",
          st == 200 and stub.last()["authorization"] == "Bearer " + KEY_B,
          "上游收到 %r" % stub.last()["authorization"])
    check("先测再存之后库里还是旧密文（探测是只读动作）",
          row_of(uid("zhangsan"))[3] == before_row[3], "cipher 变了")

    # 200 但没有模型列表：算成功，只是清单为空
    stub.mode("empty")
    st, raw, _ = call(PATH + "/test", method="POST", token=zhangsan, body={})
    check("上游 200 但结构对不上 → 仍算成功、清单为空（不能把能用的配置说成不能用）",
          st == 200 and code_of(raw) == 0 and (data_of(raw).get("models") or []) == [],
          pair(st, raw))


def group_f_error_codes(stub, zhangsan, admin, lisi):
    """错误码族：四种失败各归各的码，别混。"""
    stub.mode("401", key=KEY_A)
    st, raw, _ = call(PATH + "/test", method="POST", token=zhangsan, body={})
    check("上游 401 → 40004（凭据无效）", code_of(raw) == 40004, pair(st, raw))
    check("★ 上游原文里回显的明文 Key 被打了码（否则它会跟着响应进前端日志和截图）",
          KEY_A not in raw and "sk-****3f2a" in raw, "响应里搜到了完整 Key")

    for mode, expected, label in (("404", 40005, "上游没有 /models → 40005（说的是地址，不是 Key）"),
                                  ("302", 40005, "上游 3xx → 40005 且不跟随重定向"),
                                  ("500", 40002, "上游 5xx → 40002"),
                                  ("429", 40002, "上游限流 → 40002")):
        stub.mode(mode)
        st, raw, _ = call(PATH + "/test", method="POST", token=zhangsan, body={})
        check(label, code_of(raw) == expected, pair(st, raw))

    # 还没配的人（admin 那一行是空的）
    stub.mode("ok")
    st, raw, _ = call(PATH + "/test", method="POST", token=admin, body={})
    check("没配过 → 40006（不是 40004：用户该去填配置，不是去换 Key）",
          code_of(raw) == 40006, pair(st, raw))

    # 连不上：这个端口此刻确定没人听
    dead = stub.base_url
    stub.close()
    st, raw, _ = call(PATH + "/test", method="POST", token=lisi,
                      body={"baseUrl": dead, "apiKey": KEY_B})
    check("连不上 → 40002，文案里点名主机与端口", code_of(raw) == 40002 and "127.0.0.1" in raw,
          pair(st, raw))


def group_g_clear_and_validate(zhangsan, lisi, lisi_id):
    """清空 Key、以及参数校验。"""
    before = row_of(lisi_id)

    st, raw, _ = call(PATH + "/api-key", method="DELETE", token=lisi)
    after = row_of(lisi_id)
    check("清空 Key：密文与打码值都置 NULL", st == 200 and after[3] == "<NULL>" and after[4] == "<NULL>",
          "%r → %r" % (before[3], after[3]))
    check("清空 Key：地址与模型选择原样保留（只清凭据）",
          after[1] == before[1] and after[2] == before[2], "%r" % (after,))

    st, raw, _ = call(PATH + "/api-key", method="DELETE", token=lisi)
    check("清空 Key：幂等（本来就没有也返回 200 / code=0）",
          st == 200 and code_of(raw) == 0, pair(st, raw))
    check("清空 Key：只影响自己那一行（张三的密文还在）",
          row_of(uid("zhangsan"))[3] not in ("<NULL>",), "张三那行也被清了")

    st, raw, _ = call(PATH, method="PUT", token=zhangsan, body={
        "provider": "custom", "baseUrl": "https://" + "x" * 300 + "/v1"})
    check("参数：baseUrl 超过 255 → 400 / 10001（校验上限与列宽一致，不让数据库兜底）",
          st == 400 and code_of(raw) == 10001, pair(st, raw))

    st, raw, _ = call(PATH, method="PUT", token=zhangsan, body={
        "provider": "Bad Provider!", "baseUrl": "https://api.real.example/v1"})
    check("参数：provider 形状非法 → 400 / 10001", st == 400 and code_of(raw) == 10001, pair(st, raw))

    st, raw, _ = call(PATH, method="PUT", token=zhangsan, body={
        "provider": "custom", "baseUrl": "http://////"})
    check("参数：baseUrl 去完尾斜杠只剩 scheme → 400 / 10001", st == 400 and code_of(raw) == 10001,
          pair(st, raw))

    st, raw, _ = call(PATH, method="PUT", token=zhangsan, body={
        "provider": "custom", "baseUrl": "https://api.real.example/v1///"})
    check("参数：尾斜杠被去掉（否则会拼成 //models，有些网关直接 404）",
          st == 200 and row_of(uid("zhangsan"))[1] == "https://api.real.example/v1",
          "实际 %r" % row_of(uid("zhangsan"))[1])


def main():
    print("===== 真机：%s =====" % API_BASE)

    st, body, _ = call("/actuator/health")
    if st != 200:
        print("FAIL 后端没起来：GET /actuator/health -> %s %s" % (st, body[:200]))
        return 2
    print("PASS 后端在跑（/actuator/health -> 200）")

    if not sql_ready():
        skip("全部（约 35 条）",
             "拿不到 mysql 客户端或连不上库 —— 本脚本验的一半就是「真库上密文怎么落、时间戳怎么动」，"
             "既不能算通过，也不该算失败")
        print("\n%s（通过 %d，失败 %d，跳过 %d）"
              % ("ALL PASS" if not _failed else "HAS FAILURES",
                 len(_passed), len(_failed), len(_skipped)))
        return 0 if not _failed else 1

    ids = {}
    for name in ("admin", "zhangsan", "lisi"):
        uid_value = user_id_of(name)
        if uid_value is None:
            print("FAIL 真库里找不到账号 %s —— 本脚本假定 V3 种子用户都在" % name)
            return 2
        ids[name] = uid_value
    USER_IDS.update(ids)
    print("PASS 靶子账号：%s" % ids)

    # 自建自清：进场先清一次（上次跑崩了残留的行会让"库里只有一行"这类断言直接红）
    teardown(list(ids.values()))

    tokens = {}
    for name in ("admin", "zhangsan", "lisi"):
        st, raw, _ = call("/api/auth/login", method="POST",
                          body={"username": name, "password": PASSWORD})
        tokens[name] = data_of(raw).get("token")
        if not tokens[name]:
            print("FAIL 登录失败 %s：%s" % (name, raw[:200]))
            return 2
    print("PASS 三个账号都登录成功")

    stub = Stub()
    print("PASS 本地上游桩在 %s（不打公网）" % stub.base_url)

    # ★ 这两样都是裸字符串，混起来编译器不会拦：第一版这里把 ids 当 tokens 传了，
    # 报错发生在 20 行之后一个 `"Bearer " + token` 上
    # （TypeError: can only concatenate str (not "int") to str），看上去像 HTTP 层的问题。
    # token 在前、id 在后，与各组的形参顺序一致。
    try:
        print("\n----- A 迁移与表结构（真库独有）-----")
        group_a_schema()
        print("\n----- B 密文落库 -----")
        group_b_cipher(tokens["zhangsan"])
        print("\n----- C updated_at（★ 本脚本的主要理由）-----")
        group_c_updated_at(tokens["zhangsan"])
        print("\n----- D 归属 -----")
        group_d_ownership(tokens["zhangsan"], tokens["lisi"], tokens["admin"],
                          ids["zhangsan"], ids["lisi"])
        print("\n----- E 探测链路 -----")
        group_e_probe(stub, tokens["zhangsan"])
        print("\n----- F 错误码 -----")
        group_f_error_codes(stub, tokens["zhangsan"], tokens["admin"], tokens["lisi"])
        print("\n----- G 清空 Key 与参数校验 -----")
        group_g_clear_and_validate(tokens["zhangsan"], tokens["lisi"], ids["lisi"])
    finally:
        if stub.server.fileno() != -1:
            try:
                stub.close()
            except Exception:  # noqa: BLE001  （group_f 可能已经关过了）
                pass
        teardown(list(ids.values()))
        left = cell("SELECT COUNT(*) FROM user_ai_config;")
        check("清理：靶子行全清干净（这张表本该是空的，没有种子数据）",
              left == "0", "还剩 %r 行" % left)

    print("\n%s（通过 %d，失败 %d，跳过 %d）"
          % ("ALL PASS" if not _failed else "HAS FAILURES",
             len(_passed), len(_failed), len(_skipped)))
    for f in _failed:
        print("  FAIL: %s" % f)
    for s in _skipped:
        print("  SKIP: %s" % s)
    return 1 if _failed else 0


if __name__ == "__main__":
    sys.exit(main())
