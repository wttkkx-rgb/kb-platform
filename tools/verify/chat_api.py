#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：/api/chat/sessions* 会话四件套（§3.6.1~3.6.4）与 /api/ai/retrieve（§3.6.6）
跑在**真 MySQL** 上时是什么行为。

为什么单开一个脚本，而不是并进 doc_api.py：
    doc_api.py 造的靶子是知识库与文档（991* 段），它结尾要断言 kb_doc 回到 0 行。
    会话域需要自己的会话与消息（992* 段），两套 id 段、两套清理范围，混在一起
    会让"清干净了没有"这条断言没法写清楚。

它验证的四组事情

    A. 会话四件套在真库上的行为：创建 / 列表（归属、排序、messageCount、翻页）/
       历史消息（正序、引用反序列化）/ 归属校验的 10003 与 10004
    B. ★ chat_session.kb_ids 在真库上是 **JSON 列**：写进去 `["9002","9004"]`，
       读回来是 MySQL **规范化之后**的文本（键值之间多一个空格），不是原样那串。
       H2 里这一列退化成 VARCHAR，所以"JSON 列真的收得下、也能取回"只有这里能验。
    C. ★ 删除会话：MyBatis-Plus 的逻辑删除生成 `UPDATE chat_session SET deleted = 1`，
       语句里**不含 updated_at**，所以 MySQL 的 ON UPDATE CURRENT_TIMESTAMP(3)
       会不会真的把它推前 —— H2 对 ON UPDATE 的支持与 MySQL 不一致，
       **这一条是本脚本存在的主要理由**。同时验"消息被一起软删"。
    D. ★ 检索调试里**不需要 Python 在线**就能验的那几条：
       - 越权 kbId 全被过滤 → 短路返回 200 + 空列表（而不是带着空 kbIds 去问 Python）；
       - filterSummary.deptIds 是"自身 + 祖先"，真机上把这条规则摊开；
       - Python 不在时，整条 HTTP → AiClient → 连接失败 → 40002 的链路。
       **下发到 Python 的 kbIds 内容**这一条验不了（Python 侧目录还没建），
       由 H2 上的桩测试（ChatApiWebTest）覆盖，脚本里如实记为 SKIP。

环境变量
    KB_APP      后端直连地址，默认 http://127.0.0.1:8081
    KB_DB_*     见 lib/sqlcli.py

依赖：本机 MySQL + 后端进程。**会动数据库，但自建自清** ——
造 1 个知识库（99200000001）、6 个会话（9920000000001~9920000000006，其中一个是 lisi 的、
一个是已软删的、两个是"没有消息"的）、4 条消息（9920000000011~9920000000014）。
脚本中途通过 HTTP 创建的会话会被记下来逐一删掉（它们的 id 是雪花号，没法按段清）。
跑完按段 + 按记录 DELETE 并核对真的没了。
id 都是 11~13 位，雪花号是 19 位，撞不上。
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
import urllib.parse
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib.sqlcli import sql, scalar, sql_ready  # noqa: E402  （共用同一份 mysql 客户端）

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
ADMIN_PASS = "admin123456"

# ---- 靶子 id 段 ----------------------------------------------------------
KB_SCOPE = 99200000001          # owner = 2(zhangsan)，PRIVATE；只为了让 zhangsan 有"可见的库"
S1 = 9920000000001              # zhangsan 的：2 条活消息 + 1 条已软删消息，kb_ids 是 JSON
S2 = 9920000000002              # zhangsan 的：没有消息（last_message_at 为 NULL）
S3 = 9920000000003              # lisi 的：zhangsan 不该看见它
S4 = 9920000000004              # zhangsan 的，但已软删
S5 = 9920000000005              # zhangsan 的：没有消息，created_at 最早（钉住 COALESCE 排序）
S6 = 9920000000006              # zhangsan 的：没有消息，但 created_at 很新（03-01）
                                # ↑ 这条是排序判据的主力：last_message_at 是 NULL 而 created_at
                                #   排在 S1（02-05）之后、新建会话之前。
                                #   裸用 `ORDER BY last_message_at DESC`（NULL 排最后）它会直接掉到
                                #   整个列表的末尾 —— 只有 S5/S6 两条都是 NULL 的话，区分力太弱。
M1 = 9920000000011              # S1 的 user 消息
M2 = 9920000000012              # S1 的 assistant 消息（带 citations / latency）
M3 = 9920000000013              # S1 的 assistant 消息，deleted = 1
M4 = 9920000000014              # S3 的 user 消息

SESSION_SEG = "BETWEEN 9920000000001 AND 9920000000099"
MESSAGE_SEG = "BETWEEN 9920000000011 AND 9920000000099"

TITLE_PREFIX = "真机验证CHAT"

# 【必须】本机注入了 HTTP_PROXY=http://127.0.0.1:10774，走代理打 127.0.0.1 会得到假 502。
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

_failed = []
_skipped = []
_passed = []

# 脚本中途通过 HTTP 建的会话（id 是雪花号，只能记下来逐一清）
_created_sessions = []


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
        with _OPENER.open(req, timeout=25) as resp:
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


def session_ids(raw):
    return [s.get("sessionId") for s in (data_of(raw).get("list") or [])]


def message_ids(raw):
    return [m.get("messageId") for m in (data_of(raw) or [])] if isinstance(data_of(raw), list) else []


def page_arg(**kwargs):
    params = {k: str(v) for k, v in kwargs.items() if v is not None}
    return "/api/chat/sessions" + ("?" + urllib.parse.urlencode(params) if params else "")


def setup():
    """造靶子。失败返回 False（表结构不对 / 库连不上）。

    说明为什么 kb_info 里也要插一行：真库的 kb_info 是**空的**（种子只有部门与用户），
    而 zhangsan 在"没有任何可见知识库"时，检索调试会走 fail-closed 短路、
    根本不会调 Python。要让 D 组验到出站那条路，他至少得有一个可见的库。
    """
    ok = sql("DELETE FROM chat_message WHERE session_id %s;" % SESSION_SEG)
    ok = ok is not None and sql("DELETE FROM chat_session WHERE id %s;" % SESSION_SEG) is not None
    ok = ok and sql("DELETE FROM kb_info WHERE id = %d;" % KB_SCOPE) is not None

    ok = ok and sql(
        "INSERT INTO kb_info (id, name, code, description, visibility, owner_id) VALUES "
        "(%d, '%s范围库', 'chat_scope_kb', '检索调试用的可见库', 'PRIVATE', 2);"
        % (KB_SCOPE, TITLE_PREFIX)) is not None

    # 会话。S5 的 updated_at 显式钉在一个过去的时间上 —— C 组要断言"删完之后它往前走了"，
    # 用默认值（=插入那一刻）的话，插入与删除之间只隔几百毫秒，断言会变成一场和时钟的赛跑。
    ok = ok and sql(
        "INSERT INTO chat_session (id, user_id, title, kb_ids, last_message_at, created_at, updated_at, deleted) VALUES "
        "(%d, 2, '%s 一号', '[\"9002\",\"9004\"]', '2026-02-05 10:00:00', '2026-02-01 10:00:00', '2026-02-01 10:00:00', 0),"
        "(%d, 2, '%s 二号没有消息', NULL, NULL, '2026-02-04 10:00:00', '2026-02-04 10:00:00', 0),"
        "(%d, 3, '%s 别人的', NULL, NULL, '2026-02-06 10:00:00', '2026-02-06 10:00:00', 0),"
        "(%d, 2, '%s 已删除', NULL, NULL, '2026-02-07 10:00:00', '2026-02-07 10:00:00', 1),"
        "(%d, 2, '%s 五号没有消息', NULL, NULL, '2026-02-03 10:00:00', '2026-02-03 10:00:00', 0),"
        "(%d, 2, '%s 六号没有消息但很新', NULL, NULL, '2026-03-01 10:00:00', '2026-03-01 10:00:00', 0);"
        % (S1, TITLE_PREFIX, S2, TITLE_PREFIX, S3, TITLE_PREFIX, S4, TITLE_PREFIX, S5, TITLE_PREFIX,
           S6, TITLE_PREFIX)) is not None

    ok = ok and sql(
        "INSERT INTO chat_message (id, session_id, role, content, citations, latency_ms, rejected, created_at, deleted) VALUES "
        "(%d, %d, 'user', '年假怎么计算？', NULL, NULL, 0, '2026-02-05 09:00:00', 0),"
        "(%d, %d, 'assistant', '按员工手册，年假按工龄计算。', "
        "'[{\"index\":1,\"docId\":\"9601\",\"docTitle\":\"研发规范 v1\",\"headingPath\":\"研发规范 > 一、分支策略\","
        "\"pageNo\":3,\"segmentId\":\"9701\",\"snippet\":\"满一年五天\"}]', 2410, 0, '2026-02-05 09:01:00', 0),"
        "(%d, %d, 'assistant', '这条消息已经被删掉了', NULL, 100, 0, '2026-02-05 09:02:00', 1),"
        "(%d, %d, 'user', '别人的消息', NULL, NULL, 0, '2026-02-06 09:00:00', 0);"
        % (M1, S1, M2, S1, M3, S1, M4, S3)) is not None
    return ok


def teardown():
    """按段 + 按记录清。**不碰用户的任何数据**：只删本脚本自己造的 id。"""
    for sid in _created_sessions:
        sql("DELETE FROM chat_message WHERE session_id = %s;" % sid)
        sql("DELETE FROM chat_session WHERE id = %s;" % sid)
    sql("DELETE FROM chat_message WHERE session_id %s;" % SESSION_SEG)
    sql("DELETE FROM chat_message WHERE session_id %s;" % MESSAGE_SEG)
    sql("DELETE FROM chat_session WHERE id %s;" % SESSION_SEG)
    sql("DELETE FROM kb_info WHERE id = %d;" % KB_SCOPE)


# ----------------------------------------------------------------------
# 真库侧自己算出"应该是什么顺序、多少条"
#
# 为什么不全用硬编码数组：会话表是**应用自己的表**，真机上随时可能有别的会话。
# 实测踩过：第一次跑这份脚本时，A 组自己建的第 2 个会话被断言漏算，
# 报出来两条"神秘雪花 ID"（其实就是本脚本建的），把 `total=4` 那条硬编码打翻。
# 所以这里拿 SQL 重算一遍期望值再和接口比。
#
# ★ `db_order_without_coalesce` 是**对照组**，只用来写进失败信息：
#   如果实现写成 `ORDER BY last_message_at DESC`（MySQL 里 NULL 排最后），
#   顺序会变成什么样子 —— 报错时把两种顺序并排打出来，判据自己就说明白了。
# ----------------------------------------------------------------------
def db_alive_order(user_id):
    lines = sql("SELECT id FROM chat_session WHERE user_id = %d AND deleted = 0 "
                "ORDER BY COALESCE(last_message_at, created_at) DESC, id DESC;" % user_id)
    return [l.split("\t")[0] for l in (lines or [])]


def db_order_without_coalesce(user_id):
    lines = sql("SELECT id FROM chat_session WHERE user_id = %d AND deleted = 0 "
                "ORDER BY last_message_at IS NULL ASC, last_message_at DESC, id DESC;" % user_id)
    return [l.split("\t")[0] for l in (lines or [])]


def db_alive_total(user_id):
    return int(scalar("SELECT COUNT(*) FROM chat_session WHERE user_id = %d AND deleted = 0;"
                      % user_id) or -1)


# ======================================================================
# A 会话四件套
# ======================================================================

def group_a_sessions(zhangsan, lisi):
    # ---- 创建 ----
    st, raw, _ = call("/api/chat/sessions", method="POST", body={}, token=zhangsan)
    created_id = data_of(raw).get("sessionId")
    if created_id:
        _created_sessions.append(created_id)
    check("创建：不传标题 → 200 + title=新会话 + createdAt 非空",
          st == 200 and data_of(raw).get("title") == "新会话"
          and bool(data_of(raw).get("createdAt")), pair(st, raw))

    row = cells("SELECT user_id, title, kb_ids, last_message_at FROM chat_session WHERE id = %s;" % created_id)
    check("创建：真库里 user_id 是我、kb_ids 与 last_message_at 都是 NULL（不是空数组）",
          row is not None and row[0] == "2" and row[1] == "新会话"
          and row[2] == "NULL" and row[3] == "NULL", "行=%s" % row)

    st, raw, _ = call("/api/chat/sessions", method="POST",
                      body={"title": "CHATAPI 范围", "kbIds": ["9002", "9002", "09002", "9004"]},
                      token=zhangsan)
    scoped_id = data_of(raw).get("sessionId")
    if scoped_id:
        _created_sessions.append(scoped_id)

    # ---- 列表 ----
    # 先一次拿满（pageSize=100，DTO 的上限）当"全量基准"，排序与翻页都拿它比。
    FULL = 100
    st, raw, _ = call(page_arg(pageSize=FULL), token=zhangsan)
    ids = session_ids(raw)
    total = data_of(raw).get("total")
    db_total = db_alive_total(2)
    expected = db_alive_order(2)

    check("列表：200，且本脚本建的两个会话都出现（%s / %s）" % (created_id, scoped_id),
          st == 200 and str(created_id) in ids and str(scoped_id) in ids,
          "ids=%s created=%s scoped=%s" % (ids, created_id, scoped_id))
    check("列表：total 与真库对得上（不假设库里只有本脚本的数据）",
          total == db_total and len(ids) == min(FULL, db_total),
          "接口 total=%r 返回 %d 条；真库活会话 %d 条" % (total, len(ids), db_total))
    check("列表：★ 看不到别人的（%d）与已软删的（%d）" % (S3, S4),
          str(S3) not in ids and str(S4) not in ids, "ids=%s" % ids)
    check("★ 列表：排序 = COALESCE(last_message_at, created_at) DESC, id DESC",
          ids == expected[:len(ids)],
          "期望（真库按 COALESCE 算）=%s\n            实际=%s\n            "
          "若裸用 last_message_at 会得到=%s" % (expected[:len(ids)], ids,
                                                db_order_without_coalesce(2)[:len(ids)]))
    # 上面那条如果两边碰巧一样就没区分力，所以再单独钉最关键的一步：
    # S6 没有消息（last_message_at 为 NULL）但 created_at 是 03-01 ——
    # 它必须排在**有消息**的 S1（02-05）前面，且不在末尾。
    # 裸用 last_message_at 的实现会让 NULL 沉底，这一条必然红。
    check("★ 列表：没有消息但很新的会话（%d）压在有消息的 S1（%d）之上，NULL 不沉底"
          % (S6, S1),
          str(S6) in ids and str(S1) in ids
          and ids.index(str(S6)) < ids.index(str(S1)) and ids[-1] != str(S6),
          "S6 在第 %s 位、S1 在第 %s 位、末位是 %s（共 %d 条）"
          % (ids.index(str(S6)) if str(S6) in ids else None,
             ids.index(str(S1)) if str(S1) in ids else None,
             ids[-1] if ids else None, len(ids)))

    counts = []
    for item in (data_of(raw).get("list") or []):
        counts.append((item.get("sessionId"), item.get("messageCount"), item.get("lastMessageAt")))
    check("列表：messageCount 现算且排除已软删消息（一号=2、二号没有消息=0）",
          dict((str(i), c) for i, c, _ in counts).get(str(S1)) == 2
          and dict((str(i), c) for i, c, _ in counts).get(str(S2)) == 0,
          "明细=%s" % counts)
    check("列表：没有消息的会话 lastMessageAt 如实回传 null",
          dict((str(i), t) for i, _, t in counts).get(str(S2)) is None,
          "明细=%s" % counts)

    # 翻页不重不漏：把每页串起来，必须和"一次拿满"逐位相同。
    # 不写"第1页应该是哪两条"这类硬编码 —— 真机上还有别的会话。
    walked, page_no = [], 1
    while page_no <= 50:
        _, raw_page, _ = call(page_arg(pageSize=2, pageNum=page_no), token=zhangsan)
        got = session_ids(raw_page)
        walked.extend(got)
        if len(got) < 2:
            break
        page_no += 1
    check("列表：翻页不重不漏（pageSize=2 逐页串起来 == 一次拿满；共 %d 页）" % page_no,
          walked == ids and len(set(walked)) == len(walked),
          "串起来 %d 条=%s / 一次拿满 %d 条=%s" % (len(walked), walked, len(ids), ids))

    # ---- 历史消息 ----
    st, raw, _ = call("/api/chat/sessions/%d/messages" % S1, token=zhangsan)
    mids = [m.get("messageId") for m in (data_of(raw) or [])]
    check("历史：按时间正序 [%d, %d]，已软删的 %d 不出现" % (M1, M2, M3),
          st == 200 and mids == [str(M1), str(M2)], "实际=%s" % mids)

    msgs = {m.get("messageId"): m for m in (data_of(raw) or [])}
    m2 = msgs.get(str(M2), {})
    citations = m2.get("citations")
    check("★ 历史：citations 是真正的数组（不是转义过的 JSON 文本）",
          isinstance(citations, list) and len(citations) == 1
          and citations[0].get("docTitle") == "研发规范 v1"
          and citations[0].get("pageNo") == 3 and citations[0].get("segmentId") == "9701",
          "citations=%r" % (citations,))
    check("历史：user 消息没有 citations / latencyMs，assistant 有 latencyMs=2410",
          msgs.get(str(M1), {}).get("citations") is None
          and msgs.get(str(M1), {}).get("latencyMs") is None
          and m2.get("latencyMs") == 2410,
          "M1=%r" % (msgs.get(str(M1), {}),))

    # ---- 归属与存在性 ----
    st, raw, _ = call("/api/chat/sessions/%d/messages" % S3, token=zhangsan)
    check("归属：读别人的会话 → 403 + 10003",
          st == 403 and code_of(raw) == 10003, pair(st, raw))
    st, raw, _ = call("/api/chat/sessions/%d/messages" % S3, token=lisi)
    check("归属：本人读自己的会话 → 200", st == 200, pair(st, raw))
    st, raw, _ = call("/api/chat/sessions/9920000099999/messages", token=zhangsan)
    check("归属：不存在的会话 → 404 + 10004",
          st == 404 and code_of(raw) == 10004, pair(st, raw))
    st, raw, _ = call("/api/chat/sessions/%d/messages" % S4, token=zhangsan)
    check("归属：已软删的会话等同于不存在 → 404 + 10004",
          st == 404 and code_of(raw) == 10004, pair(st, raw))

    # ---- 参数 ----
    st, raw, _ = call("/api/chat/sessions", token=None)
    check("参数：未登录访问列表 → 401 + 10002", st == 401 and code_of(raw) == 10002, pair(st, raw))
    st, raw, _ = call(page_arg(pageSize=101), token=zhangsan)
    check("参数：pageSize=101 → 400 + 10001", st == 400 and code_of(raw) == 10001, pair(st, raw))
    st, raw, _ = call("/api/chat/sessions/abc/messages", token=zhangsan)
    check("参数：会话 ID 不是数字 → 400 + 10001（不是 500）",
          st == 400 and code_of(raw) == 10001, pair(st, raw))


# ======================================================================
# B JSON 列
# ======================================================================

def group_b_json_column(zhangsan):
    raw_value = scalar("SELECT kb_ids FROM chat_session WHERE id = %d;" % S1)
    parsed = None
    try:
        parsed = json.loads(raw_value) if raw_value else None
    except Exception:  # noqa: BLE001
        parsed = None
    check("★ JSON 列：夹具直接写进去的 [\"9002\",\"9004\"] 取回来是 MySQL 规范化后的文本",
          parsed == ["9002", "9004"] and raw_value != '["9002","9004"]',
          "库里的原文=%r（H2 里这列是 VARCHAR，会原样返回，所以这条只有真库能验）" % raw_value)

    st, raw, _ = call("/api/chat/sessions", method="POST",
                      body={"title": "CHATAPI JSON 列", "kbIds": ["9002", "9004"]}, token=zhangsan)
    new_id = data_of(raw).get("sessionId")
    if new_id:
        _created_sessions.append(new_id)
    written = scalar("SELECT kb_ids FROM chat_session WHERE id = %s;" % new_id)
    parsed_written = None
    try:
        parsed_written = json.loads(written) if written else None
    except Exception:  # noqa: BLE001
        parsed_written = None
    check("★ JSON 列：应用写进去的 JSON 数组同样被真库收下并规范化",
          st == 200 and parsed_written == ["9002", "9004"],
          "HTTP=%s 库里的原文=%r" % (st, written))


# ======================================================================
# C 删除（含真库独有那半条）
# ======================================================================

def group_c_delete(zhangsan):
    before = cells("SELECT deleted, updated_at FROM chat_session WHERE id = %d;" % S1)
    alive_before = scalar("SELECT COUNT(*) FROM chat_message WHERE session_id = %d AND deleted = 0;" % S1)
    check("删除：前置条件（S1 活着、有 2 条活消息）",
          before is not None and before[0] == "0" and alive_before == "2",
          "行=%s 活消息=%s" % (before, alive_before))

    st, raw, _ = call("/api/chat/sessions/%d" % S1, method="DELETE", token=zhangsan)
    check("删除：200 + code 0", st == 200 and code_of(raw) == 0, pair(st, raw))

    after = cells("SELECT deleted, updated_at FROM chat_session WHERE id = %d;" % S1)
    check("删除：真库上是逻辑删除（deleted=1，行还在）",
          after is not None and after[0] == "1", "行=%s" % after)

    alive_after = scalar("SELECT COUNT(*) FROM chat_message WHERE session_id = %d AND deleted = 0;" % S1)
    total_after = scalar("SELECT COUNT(*) FROM chat_message WHERE session_id = %d;" % S1)
    check("删除：消息被一起软删（活 2 → 0，总行数仍是 3）",
          alive_after == "0" and total_after == "3",
          "活=%s 总=%s" % (alive_after, total_after))

    # ★★ 本脚本最重要的一条：MP 的逻辑删除语句里没有 updated_at，
    # 于是 MySQL 的 ON UPDATE CURRENT_TIMESTAMP(3) 真的会把它推前。
    # H2 对 ON UPDATE 的支持与 MySQL 不一致，这条**只能在真库上验**。
    check("★ 删除：真库上 updated_at 真的被推前了（ON UPDATE CURRENT_TIMESTAMP 生效）",
          before is not None and after is not None and after[1] > before[1],
          "%s -> %s" % (before[1] if before else None, after[1] if after else None))

    st, raw, _ = call("/api/chat/sessions", token=zhangsan)
    check("删除：删掉的会话不再出现在列表里",
          str(S1) not in session_ids(raw), "ids=%s" % session_ids(raw))

    st, raw, _ = call("/api/chat/sessions/%d" % S1, method="DELETE", token=zhangsan)
    check("删除：再删一次 → 404 + 10004（已删会话 = 不存在）",
          st == 404 and code_of(raw) == 10004, pair(st, raw))

    st, raw, _ = call("/api/chat/sessions/%d" % S3, method="DELETE", token=zhangsan)
    check("删除：删别人的会话 → 403 + 10003，且 deleted 仍是 0",
          st == 403 and code_of(raw) == 10003
          and scalar("SELECT deleted FROM chat_session WHERE id = %d;" % S3) == "0",
          pair(st, raw))

    st, raw, _ = call("/api/chat/sessions/9920000099999", method="DELETE", token=zhangsan)
    check("删除：不存在的会话 → 404 + 10004",
          st == 404 and code_of(raw) == 10004, pair(st, raw))


# ======================================================================
# D 检索调试
# ======================================================================

def group_d_retrieve(zhangsan):
    st, raw, _ = call("/api/ai/retrieve", method="POST", body={"question": "年假"}, token=None)
    check("检索调试：未登录 → 401 + 10002", st == 401 and code_of(raw) == 10002, pair(st, raw))

    st, raw, _ = call("/api/ai/retrieve", method="POST", body={"question": "   "}, token=zhangsan)
    check("检索调试：question 空白 → 400 + 10001", st == 400 and code_of(raw) == 10001, pair(st, raw))

    st, raw, _ = call("/api/ai/retrieve", method="POST",
                      body={"question": "年假", "topK": 51}, token=zhangsan)
    check("检索调试：topK=51（上限 50）→ 400 + 10001", st == 400 and code_of(raw) == 10001, pair(st, raw))

    st, raw, _ = call("/api/ai/retrieve", method="POST",
                      body={"question": "年假", "retrievalMode": "auto"}, token=zhangsan)
    check("检索调试：retrievalMode=auto（§3.6.5 的值，调试接口不收）→ 400 + 10001",
          st == 400 and code_of(raw) == 10001, pair(st, raw))

    # ★ 越权 kbId 全部被过滤掉 → 交集为空 → Java 侧短路，**不需要 Python 在线**。
    # 这条同时证明了两件事：(1) 交集逻辑在真机上真的把不可见的库丢掉了
    # （否则 kbIds 非空、会去调 Python、拿到的是 40002 而不是这里这个 200 + 空列表）；
    # (2) filterSummary.deptIds 就是"自身 + 严格祖先"。
    st, raw, _ = call("/api/ai/retrieve", method="POST",
                      body={"question": "年假", "kbIds": ["9920000099999"]}, token=zhangsan)
    summary = data_of(raw).get("filterSummary") or {}
    check("★ 检索调试：越权 kbId 被交集丢掉 → 200 + segments 空 + 不调 Python",
          st == 200 and data_of(raw).get("segments") == [] and summary.get("kbIds") == [],
          pair(st, raw))
    check("★ 检索调试：filterSummary.deptIds = 自身(1001) + 严格祖先(1000) —— 真机上验这条规则",
          summary.get("deptIds") == ["1001", "1000"], "filterSummary=%r" % (summary,))

    # ★ 出站链路：zhangsan 有可见的库（KB_SCOPE），所以这次会真的去调 Python。
    # 本机没有 kb-ai，所以期望是"连接失败 → 40002"。
    st, raw, _ = call("/api/ai/retrieve", method="POST", body={"question": "年假"}, token=zhangsan)
    code = code_of(raw)
    if code == 40002:
        check("★ 检索调试：Python 不在时，整条 HTTP→AiClient→连接失败→40002 的链路是通的",
              st == 200, pair(st, raw))
    elif code == 0:
        skip("检索调试：出站失败 → 40002",
             "本机 8000 端口上有东西在响应，这条断言不适用（返回值 code=0）")
    else:
        check("★ 检索调试：Python 不在时应当收敛成 40002", False, pair(st, raw))

    skip("检索调试：下发到 Python 的 kbIds/deptIds 内容",
         "kb-ai 目录还没建，真机上没有对象可断言 —— 这一条由 H2 的桩测试覆盖"
         "（ChatApiWebTest：deptIds=[\"1001\",\"1000\"]、kbIds=[\"9001\",\"9002\",\"9004\"]）")


def main():
    print("===== 真机：%s =====" % API_BASE)

    st, body, _ = call("/actuator/health")
    if st != 200:
        print("FAIL 后端没起来：GET /actuator/health -> %s %s" % (st, body[:200]))
        return 2
    print("PASS 后端在跑（/actuator/health -> 200）")

    if not sql_ready():
        skip("全部（约 28 条）",
             "拿不到 mysql 客户端或连不上库 —— 本脚本的靶子要自己造，既不能算通过，也不该算失败")
        print("\n%s（通过 %d，失败 %d，跳过 %d）"
              % ("ALL PASS" if not _failed else "HAS FAILURES",
                 len(_passed), len(_failed), len(_skipped)))
        return 0 if not _failed else 1

    if not setup():
        print("FAIL 造不出靶子（chat_session / chat_message 表在不在？迁移跑过没？）")
        teardown()
        return 2

    _, login, _ = call("/api/auth/login", method="POST",
                       body={"username": "zhangsan", "password": ADMIN_PASS})
    zhangsan = data_of(login).get("token")
    _, login2, _ = call("/api/auth/login", method="POST",
                        body={"username": "lisi", "password": ADMIN_PASS})
    lisi = data_of(login2).get("token")
    if not zhangsan or not lisi:
        print("FAIL 登录失败 zhangsan=%s lisi=%s" % (login[:120], login2[:120]))
        teardown()
        return 2

    try:
        print("\n----- A 会话四件套 -----")
        group_a_sessions(zhangsan, lisi)
        print("\n----- B JSON 列（真库独有）-----")
        group_b_json_column(zhangsan)
        print("\n----- C 删除（真库独有：updated_at 的 ON UPDATE）-----")
        group_c_delete(zhangsan)
        print("\n----- D 检索调试 -----")
        group_d_retrieve(zhangsan)
    finally:
        teardown()
        time.sleep(0.2)
        left_session = scalar("SELECT COUNT(*) FROM chat_session WHERE id %s;" % SESSION_SEG)
        left_message = scalar("SELECT COUNT(*) FROM chat_message WHERE session_id %s;" % MESSAGE_SEG)
        left_created = 0
        for sid in _created_sessions:
            left_created += int(scalar("SELECT COUNT(*) FROM chat_session WHERE id = %s;" % sid) or 0)
            left_created += int(scalar("SELECT COUNT(*) FROM chat_message WHERE session_id = %s;" % sid) or 0)
        left_kb = scalar("SELECT COUNT(*) FROM kb_info WHERE id = %d;" % KB_SCOPE)
        check("清理：靶子会话/消息/知识库都清干净了（含脚本中途建的那几个雪花 ID 会话）",
              left_session == "0" and left_message == "0" and left_created == 0 and left_kb == "0",
              "session=%s message=%s created=%s kb=%s"
              % (left_session, left_message, left_created, left_kb))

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
