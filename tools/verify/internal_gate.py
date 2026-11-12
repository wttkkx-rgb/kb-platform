#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：/internal/** 的共享密钥闸门 + #36/#37 两个回调的真实行为。

为什么单开一个脚本，而不是并进 http_matrix.py：
    http_matrix.py 关心的是"/api/** 的 9 条契约在直连与经 nginx 时是否一致"，
    而这里关心的是"**另一条路径**在两层上分别是什么行为"——
    /internal/** 经 nginx 必须 404（网关禁止外网暴露），直连后端才是 401/放行。
    两者叠在一起会让人误以为 /internal/** 也属于"对外接口"。

它验证的五组事情

    A. 闸门（直连后端）
       1. 不带 X-Internal-Token → 401 + 业务码 10002 + 响应体与 /api/** 同构
       2. 密钥错 → 也是 401（不区分"没带"和"带错"，不给爆破者反馈）
       3. 拿一个**合法的用户 JWT** 打内部接口 → 仍然 401（§1.2：两套体系隔离）
    B. 密钥正确之后（2026-10-14 起 Controller 已落地，这几条的期望从 404 改成了真实结果）
       4. 空请求体 → 400 + 10001（说明进了 Controller 的参数解析，不是"路由不存在"）
       5. 合法请求体但 docId 不存在 → 200 + code 0，data.accepted=false / reason=DOC_NOT_FOUND
          （未知文档走 200 而不是 4xx，理由见 IngestCallbackVO 的类注释）
    C. 没误伤 /api/**：/api/health 匿名 200、/api/kb 匿名 401
    D. 经 nginx（80）：/internal/** 一律 404，带不带密钥都一样
    E. 真库上的那半条（**有 mysql 客户端才跑，否则 SKIP**）
       - ingest 真的把 kb_doc 推成 PARSING → READY，chunk_count 落对
       - **★ updated_at 真的被推前了**：`KbDocMapper.applyStatus` 是手写 UPDATE，
         SET 里刻意不含 updated_at 才会触发 MySQL 的 ON UPDATE CURRENT_TIMESTAMP(3)。
         H2 对 ON UPDATE 的支持与 MySQL 不一致，这条只能在真库上验。
       - 幂等与版本丢弃在真库上的表现（重复 200/applied=false、野生版本被丢弃）
       - retrieval-log 各列落对，且 **★ segment_ids 是合法 JSON**、长度与元素都对
         （H2 里那一列退化成 VARCHAR，所以"MySQL 的 JSON 列真的收得下序列化结果"
         同样只能在这里验）

    注意 E 组里有几条是重复 A/B 已验过的语义 —— 不是冗余：A/B 走的是 H2，
    E 走的是真库，而这两处最容易出现"单元测试绿、真库红"的差别（排序规则、JSON 列、
    ON UPDATE、DECIMAL 精度）。

环境变量
    KB_APP             后端直连地址，默认 http://127.0.0.1:8081
    KB_GATEWAY         网关地址，默认 http://127.0.0.1（经 nginx:80）
    KB_INTERNAL_TOKEN  内部密钥，默认取 application-dev.yml 里那个公开的开发默认值
    KB_ADMIN_USER / KB_ADMIN_PASS  登录用账号，默认 admin / admin123456
    KB_SKIP_NGINX=1    不起 nginx 时跳过 D 组（打印 SKIP，不算失败）

依赖：本机 MySQL + 后端进程；验网关那几条要 nginx；E 组要 mysql 命令行客户端。
需要登录接口可用，所以数据库必须是真的那个（H2 起不来 —— 没有种子用户）。

**E 组会动数据库，但自建自清**：造一行 kb_doc（id = 9900000000001）和若干行
ai_retrieval_log（trace_id 以 verify-ingest- 开头），跑完 DELETE 掉，结尾核对真的没了。
这一条很重要：kb_crud.py 结尾会断言 kb_doc 回到 0 行，留一行在那里会让它假红。
"""
import json
import os
import sys

# [gbk-guard] 控制台 GBK 下 decode('utf-8','replace') 可能产出 U+FFFD，print 会抛 UnicodeEncodeError 打断脚本；errors='replace' 让它变 ?，断言不受影响。
try:
    sys.stdout.reconfigure(errors="replace")
except Exception:  # noqa: BLE001
    pass
import time
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib.sqlcli import scalar, sql, sql_ready  # noqa: E402  （共用同一份 mysql 客户端）

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
GATEWAY_BASE = os.environ.get("KB_GATEWAY", "http://127.0.0.1").rstrip("/")
SKIP_NGINX = os.environ.get("KB_SKIP_NGINX") == "1"
# 与 src/main/resources/application-dev.yml 的 kb.internal.token 保持一致
INTERNAL_TOKEN = os.environ.get(
    "KB_INTERNAL_TOKEN",
    "kb-platform-dev-only-internal-token-please-replace-0123456789",
)
ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("KB_ADMIN_PASS", "admin123456")

INGEST = "/internal/ai/callback/ingest"
RETRIEVAL_LOG = "/internal/ai/callback/retrieval-log"

# 真库靶子。13 位，与雪花号（19 位）不可能撞；kb_id 随便给（V1 里没有外键约束），
# 但刻意用一个**没被任何种子用过**的值，免得与别的脚本的断言互相干扰。
TEST_DOC_ID = 9900000000001
TEST_DOC_KB_ID = 9099

# 本脚本自己造的 ai_retrieval_log 行都带这个前缀，清理时一律按它删
LOG_PREFIX = "verify-ingest-"

# 【必须】本机注入了 HTTP_PROXY=http://127.0.0.1:10774，走代理打 127.0.0.1 会得到假 502。
# 空 ProxyHandler 显式关掉代理，不依赖调用方记得 unset。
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


def call(base, path, method="GET", body=None, headers=None):
    """返回 (status, body_text)。非 2xx 不抛异常 —— 要断言的正是状态码本身。"""
    payload = None
    hdrs = dict(headers or {})
    if body is not None:
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(base + path, data=payload, method=method, headers=hdrs)
    try:
        with _OPENER.open(req, timeout=15) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def as_json(text):
    try:
        return json.loads(text)
    except Exception:  # noqa: BLE001
        return None


def pair(status, raw):
    return "HTTP=%s code=%s" % (status, (as_json(raw) or {}).get("code"))


def data_of(raw):
    return (as_json(raw) or {}).get("data") or {}


def post_internal(base, path, body, extra_headers=None):
    hdrs = {"X-Internal-Token": INTERNAL_TOKEN}
    hdrs.update(extra_headers or {})
    return call(base, path, "POST", body, hdrs)


def ingest(doc_id, status, version, **extra):
    body = {"docId": str(doc_id), "status": status, "indexVersion": version}
    body.update(extra)
    return post_internal(API_BASE, INGEST, body)


def doc_row(doc_id):
    """取 [status, chunk_count, index_version, updated_at]。查不到返回 None。"""
    parts = cells("SELECT status, chunk_count, index_version, updated_at FROM kb_doc"
                  " WHERE id = %d;" % doc_id)
    return parts if len(parts) >= 4 else None


def cells(statement):
    """取第一行的**全部列**，返回字符串列表。

    <p>不能用 `lib.sqlcli.scalar`：它只取第一列（那是给"取一个时间戳/一个计数"用的），
    拿它读多列 SQL 会安静地只返回第一列 —— 实测踩过：`SELECT session_id, message_id, ...`
    只回了个 `9001`，看起来像"库里只有一列"。
    """
    lines = sql(statement)
    if not lines:
        return []
    return lines[0].split("\t")


# ----------------------------------------------------------------------
# 各分组
# ----------------------------------------------------------------------

def group_a_gate():
    status, body = call(API_BASE, RETRIEVAL_LOG, "POST", {})
    payload = as_json(body) or {}
    check("直连：不带 X-Internal-Token 返回 401", status == 401, "实际 %s" % status)
    check("直连：业务码是 10002", payload.get("code") == 10002, "实际 %r" % payload.get("code"))
    check("直连：文案是内部接口专用的那句（不是「登录已过期」）",
          payload.get("message") == "内部接口凭据缺失或无效",
          "实际 %r" % payload.get("message"))
    check("直连：响应体与 /api/** 同构（code/message/data/traceId 四个字段都在）",
          set(payload) >= {"code", "message", "data", "traceId"},
          "实际字段 %s" % sorted(payload))
    check("直连：不是一个裸的 HTML 错误页", "<html" not in body.lower())

    status, body = call(API_BASE, RETRIEVAL_LOG, "POST", {},
                        {"X-Internal-Token": "definitely-not-the-token-0123456789"})
    check("直连：密钥错误返回 401", status == 401, "实际 %s" % status)
    check("直连：密钥错误与「没带」的业务码一致（不给爆破者反馈）",
          (as_json(body) or {}).get("code") == 10002)

    st, login_body = call(API_BASE, "/api/auth/login", "POST",
                          {"username": ADMIN_USER, "password": ADMIN_PASS})
    jwt = ((as_json(login_body) or {}).get("data") or {}).get("token")
    if not jwt:
        check("能拿到一个合法 JWT（用于验证两套体系隔离）", False,
              "登录失败 %s %s" % (st, login_body[:160]))
    else:
        status, body = call(API_BASE, RETRIEVAL_LOG, "POST", {},
                            {"Authorization": "Bearer " + jwt})
        check("直连：合法用户 JWT 打内部接口仍 401（文档 §1.2 两套体系隔离）",
              status == 401, "实际 %s" % status)

    check("直连：GET 方法同样受闸门管（不是只挡 POST）",
          call(API_BASE, RETRIEVAL_LOG, "GET")[0] == 401)


def group_b_past_the_gate():
    st, raw = post_internal(API_BASE, INGEST, {})
    check("直连：ingest 空请求体 → 400（Controller 已落地，不再是 404）",
          st == 400, "实际 %s" % pair(st, raw))
    check("直连：400 的业务码是 10001（请求体校验失败，不是「接口不存在」）",
          (as_json(raw) or {}).get("code") == 10001, "实际 %s" % pair(st, raw))

    st, raw = post_internal(API_BASE, RETRIEVAL_LOG, {})
    check("直连：retrieval-log 空请求体 → 400 + 10001",
          st == 400 and (as_json(raw) or {}).get("code") == 10001, "实际 %s" % pair(st, raw))

    st, raw = ingest(999999999, "PARSING", 1)
    check("直连：docId 不存在的 ingest → 200 + code 0（走 4xx 会让 Python 的 HTTP 客户端抛异常）",
          st == 200 and (as_json(raw) or {}).get("code") == 0, "实际 %s" % pair(st, raw))
    check("直连：accepted=false（不假装成功）", data_of(raw).get("accepted") is False,
          "实际 %r" % data_of(raw).get("accepted"))
    check("直连：reason=DOC_NOT_FOUND（Python 据此告警而不是重试）",
          data_of(raw).get("reason") == "DOC_NOT_FOUND", "实际 %r" % data_of(raw).get("reason"))


def group_c_no_collateral():
    check("直连：/api/health 匿名仍 200", call(API_BASE, "/api/health")[0] == 200)
    check("直连：/api/kb 匿名仍 401（走的是 JWT 那条线）",
          call(API_BASE, "/api/kb")[0] == 401)


def group_d_gateway():
    status, body = call(GATEWAY_BASE, INGEST, "POST", {})
    check("经 nginx：/internal/** 返回 404（网关禁止外网暴露，文档 §1.1）",
          status == 404, "实际 %s" % status)
    check("经 nginx：404 来自 nginx 而不是后端（后端会给同构 JSON，这里不是）",
          "<html" in body.lower() or body.strip() == "", "实际 %r" % body[:120])
    status, body = call(GATEWAY_BASE, INGEST, "POST", {}, {"X-Internal-Token": INTERNAL_TOKEN})
    check("经 nginx：即使带上正确密钥也照挡 404（不给外部留后门）",
          status == 404, "实际 %s" % status)
    check("经 nginx：/api/health 仍 200（反代没被误伤）",
          call(GATEWAY_BASE, "/api/health")[0] == 200)


def group_e_real_db():
    log_trace_id = LOG_PREFIX + str(int(time.time()))

    # 先清掉上一轮可能残留的（脚本中途崩过就会留）
    sql("DELETE FROM kb_doc WHERE id = %d;" % TEST_DOC_ID)
    sql("DELETE FROM ai_retrieval_log WHERE trace_id LIKE '%s%%';" % LOG_PREFIX)

    inserted = sql(
        "INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, status,"
        " chunk_count, index_version, uploaded_by)"
        " VALUES (%d, %d, '回调验证-真库靶子', 'verify.pdf', 'pdf', 'PENDING', 0, 1, 2);"
        % (TEST_DOC_ID, TEST_DOC_KB_ID))
    before = doc_row(TEST_DOC_ID)
    if inserted is None or before is None:
        skip("E 组剩下的 %d 条" % 7, "连不上库 / 造不出靶子行（表结构不对？）")
        return
    check("真库：造出靶子行（id=%d，PENDING，index_version=1）" % TEST_DOC_ID, True)
    before_updated = before[3]

    # --- 前进到 PARSING ---
    st, raw = ingest(TEST_DOC_ID, "PARSING", 1)
    check("真库：PARSING 回调 applied=true（H2 那一半在 InternalCallbackWebTest）",
          st == 200 and data_of(raw).get("applied") is True,
          "实际 %s data=%r" % (pair(st, raw), data_of(raw)))
    row = doc_row(TEST_DOC_ID)
    check("真库：kb_doc.status 真的变成了 PARSING", bool(row) and row[0] == "PARSING",
          "实际 %r" % (row and row[0]))

    # DATETIME(3) 是毫秒精度，等一下让新时间戳必然更大
    time.sleep(0.35)
    st, raw = ingest(TEST_DOC_ID, "READY", 1, chunkCount=12)
    check("真库：READY 回调（带 chunkCount=12）applied=true",
          st == 200 and data_of(raw).get("applied") is True, "实际 %s" % pair(st, raw))
    row = doc_row(TEST_DOC_ID)
    check("真库：status=READY 且 chunk_count=12",
          bool(row) and row[0] == "READY" and row[1] == "12", "实际 %r" % (row,))
    check("真库：★ updated_at 被推前了（手写 UPDATE 的 SET 里没有 updated_at，"
          "MySQL 的 ON UPDATE 才真的生效）",
          bool(row) and row[3] > before_updated,
          "before=%s after=%s" % (before_updated, row and row[3]))

    # --- 幂等：重复回调不该再动那一行 ---
    st, raw = ingest(TEST_DOC_ID, "READY", 1, chunkCount=99)
    data = data_of(raw)
    check("真库：重复回调 accepted=true / applied=false / reason=DUPLICATE",
          st == 200 and data.get("accepted") is True and data.get("applied") is False
          and data.get("reason") == "DUPLICATE",
          "实际 %s data=%r" % (pair(st, raw), data))
    row = doc_row(TEST_DOC_ID)
    check("真库：重复回调没把 chunk_count 改成 99（「不重复流转」的可观测证据）",
          bool(row) and row[1] == "12", "实际 %r" % (row and row[1]))

    # --- 版本判据：Java 从没发起过的版本号一律丢弃 ---
    st, raw = ingest(TEST_DOC_ID, "EMBEDDING", 2)
    data = data_of(raw)
    check("真库：野生版本的回调被丢弃（reason=UNKNOWN_VERSION，不是顺手接受）",
          st == 200 and data.get("applied") is False and data.get("reason") == "UNKNOWN_VERSION",
          "实际 %s data=%r" % (pair(st, raw), data))
    row = doc_row(TEST_DOC_ID)
    check("真库：丢弃之后状态与版本都没被改（仍是 READY / v1）",
          bool(row) and row[0] == "READY" and row[2] == "1", "实际 %r" % (row,))

    # --- #37 检索日志：JSON 列只能在真库上验 ---
    st, raw = post_internal(API_BASE, RETRIEVAL_LOG, {
        "traceId": log_trace_id,
        "sessionId": "9001",
        "messageId": "9002",
        "question": "  年假有几天  ",
        "hit": True,
        "rejected": False,
        "topScore": 0.87654,
        "segmentIds": ["9701", "9702"],
        "latencyMs": 321,
    })
    check("真库：retrieval-log 落库成功（code 0）",
          st == 200 and (as_json(raw) or {}).get("code") == 0, "实际 %s" % pair(st, raw))

    parts = cells("SELECT session_id, message_id, question, hit, rejected, top_score, latency_ms"
                  " FROM ai_retrieval_log WHERE trace_id = '%s';" % log_trace_id)
    check("真库：各列落对（session/message/question 去空白/hit/rejected/top_score/latency）",
          parts == ["9001", "9002", "年假有几天", "1", "0", "0.87654", "321"],
          "实际 %r" % (parts,))

    json_check = cells("SELECT JSON_VALID(segment_ids), JSON_LENGTH(segment_ids),"
                       " JSON_UNQUOTE(JSON_EXTRACT(segment_ids, '$[1]'))"
                       " FROM ai_retrieval_log WHERE trace_id = '%s';" % log_trace_id)
    check("真库：★ segment_ids 是合法 JSON 且长度/元素都对"
          "（H2 里那列是 VARCHAR，只有真库能验 JSON 列收不收得下）",
          json_check == ["1", "2", "9702"], "实际 %r" % (json_check,))

    # --- 自清 ---
    sql("DELETE FROM kb_doc WHERE id = %d;" % TEST_DOC_ID)
    sql("DELETE FROM ai_retrieval_log WHERE trace_id LIKE '%s%%';" % LOG_PREFIX)
    left_doc = scalar("SELECT COUNT(*) FROM kb_doc WHERE id = %d;" % TEST_DOC_ID)
    left_log = scalar("SELECT COUNT(*) FROM ai_retrieval_log WHERE trace_id LIKE '%s%%';" % LOG_PREFIX)
    check("真库：清理干净（靶子行与日志行都物理删掉了 —— kb_crud.py 结尾会断言 kb_doc 是 0 行）",
          left_doc == "0" and left_log == "0",
          "剩下 kb_doc=%s ai_retrieval_log=%s" % (left_doc, left_log))


def main():
    print("===== A/B/C 直连后端 %s =====" % API_BASE)

    status, body = call(API_BASE, "/actuator/health")
    if status != 200:
        print("FAIL 后端没起来：GET /actuator/health -> %s %s" % (status, body[:200]))
        return 2
    print("PASS 后端在跑（/actuator/health -> 200）")

    group_a_gate()
    group_b_past_the_gate()
    group_c_no_collateral()

    print("\n===== D 网关 %s =====" % GATEWAY_BASE)
    if SKIP_NGINX:
        skip("nginx 入口（4 条）", "KB_SKIP_NGINX=1")
    else:
        group_d_gateway()

    print("\n===== E 真库（H2 证不了的那半条）=====")
    if not sql_ready():
        skip("E 组（10 条）",
             "拿不到 mysql 客户端或连不上库 —— 这里验的是 MySQL 特有行为（ON UPDATE / JSON 列），"
             "既不能算通过，也不该算失败")
    else:
        group_e_real_db()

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
