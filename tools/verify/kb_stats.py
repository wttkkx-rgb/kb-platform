#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：`GET /api/kb/stats` 统计看板（§3.3.6）与 V4 迁移，在**真 MySQL** 上是什么行为。

为什么单开一个脚本
    `kb_crud.py` 的靶子是知识库、`doc_api.py` 是文档（991* 段）、`chat_api.py` 是会话
    （992* 段）。统计域要的是**检索日志**这张表，它自己的 id 段（993000000x1 段）和
    自己的清理范围；混进别的脚本会让"清干净了没有"这条断言没法写清楚。

它验证的六组事情

    A. ★ V4 迁移真的落到了真库上：`ai_retrieval_log.kb_id` 这一列存在（bigint / 可空）、
       复合索引 `idx_kb_created` 的列序是 (kb_id, created_at)、flyway 版本到 4。
       H2 那套测试**验不了这一段** —— schema-kbdemo.sql 是按最终形态直接建表的，
       H2 既不跑 Flyway，也不认 MySQL 的 `KEY name (col)` 语法。

    B. ★ 单库统计的七个字段，与"拿 SQL 自己独立重算一遍"的结果逐项对齐。
       重算用的是与实现**不同**的写法（Python 里补零、Python 里算 nearest-rank），
       所以它验的是"数对不对"，不是"实现的 SQL 又跑了一遍"。
       这里能验到而 H2 验不到的东西：
         - `created_at` 是 **DATETIME(3)**：毫秒真的存下来了，
           且 `CAST(created_at AS DATE)` 能把同一天里毫秒不同的行归到一组；
         - 真库的 `utf8mb4_0900_ai_ci` 排序规则下，`ORDER BY question ASC` 的实际顺序
           （期望值由 SQL 自己算，所以中文怎么排都对得上）；
         - MySQL 的 `AVG(int)` 返回 DECIMAL，取整口径与 Java 的 Math.round 是否一致。

    C. ★ 权限范围必须与列表接口**同一个**：`/api/kb/stats` 不传 kbId 时算出来的那些数，
       必须等于"拿 `GET /api/kb` 返回的可见库集合去重算"的结果。这一条同时钉两件事 ——
       统计用的是 `accessibleKbIds` 这个唯一入口，以及越权/别人的库真的没被算进来。

    D. 默认窗口（不传 `from`/`to`）：近 7 天、末点必须是**今天**；
       夹具是 2023-05 的，必然整段落在窗口外 → `topQueries` 一条都不该有。
       顺带钉住 `docCoverage` **与时间窗口无关**（换窗口它不该动）。

    E. `#37` 回调那条链的另一半：走真 HTTP 上报带 `kbId` 的检索日志，
       断言它真的写进了 V4 那一列（而不是被宽容降级吃成 NULL），
       且刚写进去的那条**立刻**能在默认窗口的统计里查到 —— 端到端闭环。

    F. 失败码与路由：参数错 → 400/10001（`kbId` 非数字、日期格式、`from > to`、
       超 366 天），无权与不存在**都给** 403/10003（不区分，防止拿它探测 ID 是否存在）；
       末尾再确认 `/api/kb/stats` 没被 `/api/kb/{id}` 抢走（详情接口仍按 id 正常返回）。

    另外两条"真库独有"的判据散在 B、C 里，别以为没有：
      - B：`segment_ids` **完全不参与统计** —— 夹具里有一条"命中但 `segment_ids` 为
        NULL"的行，它照样要计入命中（旧方案靠 `segment_ids` 反查，正是会漏掉这类行）；
      - C：`kb_id` 为 NULL 的历史行不计入任何按库统计（用一条专属问题文本反向证明
        它没出现在 `topQueries` 里）。

环境变量
    KB_APP               后端直连地址，默认 http://127.0.0.1:8081
    KB_INTERNAL_TOKEN    内部密钥；默认取 application-dev.yml 里那个公开的开发默认值
    KB_DB_*              见 lib/sqlcli.py

依赖：本机 MySQL + 后端进程。**会动数据库，但自建自清** ——
造 3 个知识库（99300000001 PRIVATE/zhangsan、99300000002 INTERNAL/lisi、
99300000003 PRIVATE/lisi 用来验隔离）、5 篇文档（99300000011~15）、
11 条检索日志（99300000021~31，外加 2 条由 HTTP 回调实时写入、id 是雪花号）。
跑完按段 + 按问题前缀 + 按 kb_id 三种方式 DELETE，并核对真的归零。
id 都是 11 位，雪花号是 19 位，撞不上。

【关于索引：这里验到哪一步】"索引存在、列序是 (kb_id, created_at)" 是硬断言。
"查询真的走上了这个索引"只把 EXPLAIN 打出来留档、不当断言 ——
本表在真机上是几十行的小表（2026-10-16 实际跑出来是 8 行），
优化器选全表扫描也是合理的，那种情况下断言会变成一条假的失败。
（留档的价值在于：这次实际打出来的是 `key=idx_kb_created` + `Using index`，
说明这条路是通的；等表长到几万行时再回来看这份输出才有意义。）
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
from decimal import Decimal, ROUND_CEILING, ROUND_HALF_UP

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib.sqlcli import sql, scalar, sql_ready  # noqa: E402  （共用同一份 mysql 客户端）

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
PASSWORD = "admin123456"
INTERNAL_TOKEN = os.environ.get(
    "KB_INTERNAL_TOKEN",
    "kb-platform-dev-only-internal-token-please-replace-0123456789")

# ---- 靶子 id 段 ----------------------------------------------------------
KB_PRIVATE = 99300000001        # owner = 2(zhangsan)，PRIVATE：单库精确对账用它
KB_INTERNAL = 99300000002       # owner = 3(lisi)，INTERNAL：全公司可读，验"并集范围"
KB_OTHERS = 99300000003         # owner = 3(lisi)，PRIVATE 且无授权：zhangsan 绝不该看到

D1 = 99300000011                # KB_PRIVATE，READY，未删
D2 = 99300000012                # KB_PRIVATE，PENDING（进分母不进分子）
D3 = 99300000013                # KB_PRIVATE，READY 但 deleted = 1（两个数都不该进）
D4 = 99300000014                # KB_INTERNAL，READY
D5 = 99300000015                # KB_OTHERS，READY

L1 = 99300000021                # 05-01 10:00:00.000  hit=1 lat=100
L2 = 99300000022                # 05-01 10:00:00.500  hit=1 lat=200   ← 同一秒不同毫秒
L3 = 99300000023                # 05-02  hit=0 rej=1 lat=1000
L4 = 99300000024                # 05-03 23:59:59.999  hit=1 lat=4000  ← 毫秒存不存得住
L5 = 99300000025                # 05-04 00:00:00.000  hit=1 lat=8000  ← 与上一条分属两天
L6 = 99300000026                # 05-05  hit=1 lat=2000  segment_ids = NULL（反向证明）
L7 = 99300000027                # 05-06  挂在 KB_INTERNAL 上，zhangsan 也该算进去
L8 = 99300000028                # 05-01  挂在 KB_OTHERS 上，zhangsan 绝不该算进去
L9 = 99300000029                # 05-01  kb_id 为 NULL（历史行），任何按库统计都不该算
L10 = 99300000030               # 05-06  '甲问题'（同频次的第二个排序键用）
L11 = 99300000031               # 05-06  '乙问题'

Q_PREFIX = "真机统计"
Q_TWICE = Q_PREFIX + " 年假有几天"      # ×2，全命中
Q_TWICE_ALT = Q_PREFIX + " 年假有几天？"  # ×1，没命中 → hit=false 的那类 bad case
Q_FLOW = Q_PREFIX + " 报销流程"          # ×2，全命中
Q_OTHERS = Q_PREFIX + " 别人库的问题"
Q_NO_KB = Q_PREFIX + " 无归属"
Q_INTERNAL = Q_PREFIX + " 制度问题"
Q_JIA = Q_PREFIX + " 甲问题"
Q_YI = Q_PREFIX + " 乙问题"
Q_CALLBACK = Q_PREFIX + " 回调上报"

KB_SEG = "IN (%d, %d, %d)" % (KB_PRIVATE, KB_INTERNAL, KB_OTHERS)
DOC_SEG = "BETWEEN 99300000011 AND 99300000019"
LOG_SEG = "BETWEEN 99300000021 AND 99300000039"
LIKE_PREFIX = "'" + Q_PREFIX + "%'"

# 固定窗口：夹具全在 2023-05，早于本项目存在的时间，真实数据不可能落进来。
W_FROM = "2023-05-01 00:00:00"
W_TO = "2023-05-08 00:00:00"
W_PARAMS = "from=2023-05-01&to=2023-05-07"
W_DAYS = ["2023-05-0%d" % d for d in range(1, 8)]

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
    """取一行的多列。★ 不能用 scalar()：它只回第一列，喂多列 SELECT 会静默只回一格。"""
    lines = sql(statement)
    if not lines:
        return None
    return lines[0].split("\t")


def call(path, method="GET", body=None, token=None, headers=None):
    """返回 (status, body_text, response_headers)。非 2xx 不抛异常 —— 要断言的就是状态码。"""
    payload = None
    hdrs = dict(headers or {})
    if token:
        hdrs["Authorization"] = "Bearer " + token
    if body is not None:
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(API_BASE + path, data=payload, method=method, headers=hdrs)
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


def brief(raw, n=220):
    return raw[:n].replace("\n", " ")


# ----------------------------------------------------------------------
# 期望值：拿 SQL 独立重算一遍
#
# ★ 为什么不硬编码：ai_retrieval_log 是应用自己的表，真机上随时可能有别的行。
#   自己造的那几条算得准，别人的行算不准 —— 与其赌"只有我的数据"，
#   不如把查询条件写成和实现同一个 WHERE，让 SQL 自己给出期望值。
#   这样连真库的排序规则、AVG 的取整一起验了，而且换个环境也照样对。
# ----------------------------------------------------------------------
def rnd4(num, den):
    """与 Java 侧 rate() 同口径：分母 <= 0 返回 0，否则四舍五入到 4 位小数。"""
    if den <= 0:
        return 0.0
    return float((Decimal(num) / Decimal(den)).quantize(Decimal("0.0001"), rounding=ROUND_HALF_UP))


def nearest_rank(vals):
    """nearest-rank 的 P95：升序第 ceil(0.95n) 个真实值。空样本返回 0。"""
    if not vals:
        return 0
    rank = int((Decimal(len(vals)) * Decimal("0.95")).to_integral_value(rounding=ROUND_CEILING))
    return sorted(vals)[rank - 1]


def exp_scalars(scope_sql):
    row = cells(
        "SELECT COUNT(*), IFNULL(SUM(hit = 1), 0), IFNULL(SUM(rejected = 1), 0), "
        "IFNULL(AVG(latency_ms), 0) "
        "FROM ai_retrieval_log "
        "WHERE kb_id IN %s AND created_at >= '%s' AND created_at < '%s';"
        % (scope_sql, W_FROM, W_TO))
    if row is None:
        return None
    total, hit, rej, avg = int(row[0]), int(row[1]), int(row[2]), Decimal(row[3])
    lats = [int(x) for x in (sql(
        "SELECT latency_ms FROM ai_retrieval_log "
        "WHERE kb_id IN %s AND created_at >= '%s' AND created_at < '%s' "
        "ORDER BY latency_ms ASC, id ASC;" % (scope_sql, W_FROM, W_TO)) or [])]
    return {
        "total": total,
        "hit": hit,
        "reject": rej,
        "hitRate": rnd4(hit, total),
        "rejectRate": rnd4(rej, total),
        "avg": int(avg.quantize(Decimal(1), rounding=ROUND_HALF_UP)),
        "p95": nearest_rank(lats),
    }


def exp_trend(scope_sql):
    got = {}
    for line in (sql(
            "SELECT DATE(created_at), COUNT(*), IFNULL(SUM(hit = 1), 0), IFNULL(SUM(rejected = 1), 0) "
            "FROM ai_retrieval_log "
            "WHERE kb_id IN %s AND created_at >= '%s' AND created_at < '%s' "
            "GROUP BY DATE(created_at);" % (scope_sql, W_FROM, W_TO)) or []):
        d, c, h, r = line.split("\t")
        got[d] = (int(c), int(h), int(r))
    out = []
    for d in W_DAYS:
        c, h, r = got.get(d, (0, 0, 0))
        out.append({"date": d, "requestCount": c, "hitRate": rnd4(h, c), "rejectRate": rnd4(r, c)})
    return out


def exp_top(scope_sql, limit=20):
    out = []
    for line in (sql(
            "SELECT question, COUNT(*) AS cnt, IFNULL(SUM(hit = 1), 0) "
            "FROM ai_retrieval_log "
            "WHERE kb_id IN %s AND created_at >= '%s' AND created_at < '%s' "
            "GROUP BY question ORDER BY cnt DESC, question ASC LIMIT %d;"
            % (scope_sql, W_FROM, W_TO, limit)) or []):
        parts = line.split("\t")
        out.append(("\t".join(parts[:-2]), int(parts[-2]), int(parts[-1]) > 0))
    return out


def exp_doc_coverage(scope_sql):
    row = cells("SELECT COUNT(*), IFNULL(SUM(status = 'READY'), 0) FROM kb_doc "
                "WHERE deleted = 0 AND kb_id IN %s;" % scope_sql)
    total, ready = int(row[0]), int(row[1])
    return rnd4(ready, total), total, ready


def api_top(data):
    return [(t["question"], int(t["count"]), bool(t["hit"])) for t in (data.get("topQueries") or [])]


def api_trend(data):
    return [{"date": p["date"], "requestCount": int(p["requestCount"]),
             "hitRate": float(p["hitRate"]), "rejectRate": float(p["rejectRate"])}
            for p in (data.get("trend") or [])]


def questions(data):
    return [t["question"] for t in (data.get("topQueries") or [])]


# ----------------------------------------------------------------------
def setup():
    """造靶子。失败返回 False（表结构不对 / 库连不上 / V4 没跑）。"""
    ok = sql("DELETE FROM ai_retrieval_log WHERE id %s;" % LOG_SEG) is not None
    ok = ok and sql("DELETE FROM ai_retrieval_log WHERE kb_id %s;" % KB_SEG) is not None
    ok = ok and sql("DELETE FROM ai_retrieval_log WHERE question LIKE %s;" % LIKE_PREFIX) is not None
    ok = ok and sql("DELETE FROM kb_doc WHERE id %s;" % DOC_SEG) is not None
    ok = ok and sql("DELETE FROM kb_info WHERE id %s;" % KB_SEG) is not None

    ok = ok and sql(
        "INSERT INTO kb_info (id, name, code, description, visibility, owner_id) VALUES "
        "(%d, '%s私有库', 'stats_private', '真机验证用，跑完会删', 'PRIVATE', 2),"
        "(%d, '%s公开库', 'stats_internal', '真机验证用，跑完会删', 'INTERNAL', 3),"
        "(%d, '%s别人库', 'stats_others', '真机验证用，跑完会删', 'PRIVATE', 3);"
        % (KB_PRIVATE, Q_PREFIX, KB_INTERNAL, Q_PREFIX, KB_OTHERS, Q_PREFIX)) is not None

    ok = ok and sql(
        "INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, file_size, status, "
        "chunk_count, index_version, uploaded_by, deleted) VALUES "
        "(%d, %d, '%s 就绪',  'a.pdf',  'pdf', 1024, 'READY',   3, 1, 2, 0),"
        "(%d, %d, '%s 待解析','b.docx', 'docx', 1024, 'PENDING', 0, 1, 2, 0),"
        "(%d, %d, '%s 已删',  'c.pdf',  'pdf', 1024, 'READY',   3, 1, 2, 1),"
        "(%d, %d, '%s 公开就绪','d.md', 'md',   1024, 'READY',   5, 1, 3, 0),"
        "(%d, %d, '%s 别人就绪','e.md', 'md',   1024, 'READY',   2, 1, 3, 0);"
        % (D1, KB_PRIVATE, Q_PREFIX, D2, KB_PRIVATE, Q_PREFIX, D3, KB_PRIVATE, Q_PREFIX,
           D4, KB_INTERNAL, Q_PREFIX, D5, KB_OTHERS, Q_PREFIX)) is not None

    # 日志。L4/L5 刻意压在两天交界上（23:59:59.999 与次日 00:00:00.000），
    # 用来同时验 DATETIME(3) 的毫秒和"半开区间 + 按日分组"这两件事。
    ok = ok and sql(
        "INSERT INTO ai_retrieval_log "
        "(id, trace_id, kb_id, question, hit, rejected, top_score, segment_ids, latency_ms, created_at) VALUES "
        "(%d, '%s', %d, '%s', 1, 0, 0.83, '[\"9701\"]', 100, '%s 10:00:00.000'),"
        "(%d, '%s', %d, '%s', 1, 0, 0.81, NULL,          200, '%s 10:00:00.500'),"
        "(%d, '%s', %d, '%s', 0, 1, NULL,  NULL,         1000, '2023-05-02 10:00:00.000'),"
        "(%d, '%s', %d, '%s', 1, 0, 0.66, '[\"9702\"]',  4000, '2023-05-03 23:59:59.999'),"
        "(%d, '%s', %d, '%s', 1, 0, 0.61, NULL,          8000, '2023-05-04 00:00:00.000'),"
        "(%d, '%s', %d, '%s', 1, 0, 0.52, NULL,          2000, '2023-05-05 10:00:00.000'),"
        "(%d, '%s', %d, '%s', 1, 0, 0.70, '[\"9703\"]',   300, '2023-05-06 09:00:00.000'),"
        "(%d, '%s', %d, '%s', 1, 0, 0.90, NULL,             1, '2023-05-01 10:00:00.000'),"
        "(%d, '%s', NULL, '%s', 1, 0, 1.00, NULL,       99999, '2023-05-01 10:00:00.000'),"
        "(%d, '%s', %d, '%s', 1, 0, 0.40, NULL,           500, '2023-05-06 11:00:00.000'),"
        "(%d, '%s', %d, '%s', 0, 0, NULL,  NULL,          500, '2023-05-06 12:00:00.000');"
        % (L1, "stats-%d" % L1, KB_PRIVATE, Q_TWICE, "2023-05-01",
           L2, "stats-%d" % L2, KB_PRIVATE, Q_TWICE, "2023-05-01",
           L3, "stats-%d" % L3, KB_PRIVATE, Q_TWICE_ALT,
           L4, "stats-%d" % L4, KB_PRIVATE, Q_FLOW,
           L5, "stats-%d" % L5, KB_PRIVATE, Q_FLOW,
           L6, "stats-%d" % L6, KB_PRIVATE, Q_FLOW,
           L7, "stats-%d" % L7, KB_INTERNAL, Q_INTERNAL,
           L8, "stats-%d" % L8, KB_OTHERS, Q_OTHERS,
           L9, "stats-%d" % L9, Q_NO_KB,
           L10, "stats-%d" % L10, KB_PRIVATE, Q_JIA,
           L11, "stats-%d" % L11, KB_PRIVATE, Q_YI)) is not None
    return ok


def teardown():
    """三种口径清：按 id 段、按问题前缀（回调写的行是雪花号）、按 kb_id。不碰用户其它数据。"""
    sql("DELETE FROM ai_retrieval_log WHERE id %s;" % LOG_SEG)
    sql("DELETE FROM ai_retrieval_log WHERE question LIKE %s;" % LIKE_PREFIX)
    sql("DELETE FROM ai_retrieval_log WHERE kb_id %s;" % KB_SEG)
    sql("DELETE FROM kb_doc WHERE id %s;" % DOC_SEG)
    sql("DELETE FROM kb_doc WHERE kb_id %s;" % KB_SEG)
    sql("DELETE FROM kb_grant WHERE kb_id %s;" % KB_SEG)
    sql("DELETE FROM kb_info WHERE id %s;" % KB_SEG)


def group_a_v4_migration():
    print("\n----- A V4 迁移的产物（H2 验不了这一段）-----")
    ver = scalar("SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history;")
    check("flyway 已经跑到（含越过）V4", bool(ver) and int(ver) >= 4, "当前最大版本 = %s" % ver)

    kind = scalar("SELECT CONCAT(DATA_TYPE, '|', IS_NULLABLE) FROM information_schema.COLUMNS "
                  "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ai_retrieval_log' "
                  "AND COLUMN_NAME = 'kb_id';")
    check("ai_retrieval_log.kb_id 存在，类型 bigint 且允许 NULL（历史行没有值）",
          kind == "bigint|YES", "实际 = %s" % kind)

    rows = sql("SHOW INDEX FROM ai_retrieval_log WHERE Key_name = 'idx_kb_created';") or []
    cols = [r.split("\t")[4] for r in rows]
    check("复合索引 idx_kb_created 的列序是 (kb_id, created_at)（等值在前、范围在后）",
          cols == ["kb_id", "created_at"], "实际 = %s" % cols)

    # 留档：小表上优化器多半选全表扫描，所以"走没走上"不当断言
    plan = sql("EXPLAIN SELECT COUNT(*) FROM ai_retrieval_log "
               "WHERE kb_id IN (%d) AND created_at >= '%s' AND created_at < '%s';"
               % (KB_PRIVATE, W_FROM, W_TO))
    print("   [留档] EXPLAIN: %s" % (" / ".join(plan) if plan else "(拿不到)"))


def group_b_single_kb(zhangsan):
    print("\n----- B 单库：七个字段 vs 拿 SQL 独立重算 -----")
    scope = "(%d)" % KB_PRIVATE
    exp = exp_scalars(scope)
    cov, doc_total, doc_ready = exp_doc_coverage(scope)

    st, raw, _ = call("/api/kb/stats?kbId=%d&%s" % (KB_PRIVATE, W_PARAMS), token=zhangsan)
    if not check("HTTP 200 / code 0", st == 200 and code_of(raw) == 0, brief(raw)):
        return
    d = data_of(raw)

    check("docCoverage = %s（SQL: %d 篇就绪 / %d 篇未删）" % (cov, doc_ready, doc_total),
          abs(float(d["docCoverage"]) - cov) < 1e-9, "接口 = %s" % d["docCoverage"])
    check("hitRate = %s（命中 %d / 总 %d）" % (exp["hitRate"], exp["hit"], exp["total"]),
          abs(float(d["hitRate"]) - exp["hitRate"]) < 1e-9, "接口 = %s" % d["hitRate"])
    check("rejectRate = %s（拒答 %d / 总 %d）" % (exp["rejectRate"], exp["reject"], exp["total"]),
          abs(float(d["rejectRate"]) - exp["rejectRate"]) < 1e-9, "接口 = %s" % d["rejectRate"])
    check("avgLatencyMs = %d（MySQL 的 AVG(int) 是 DECIMAL，取整口径要一致）" % exp["avg"],
          int(d["avgLatencyMs"]) == exp["avg"], "接口 = %s" % d["avgLatencyMs"])
    check("p95LatencyMs = %d（nearest-rank：升序第 ceil(0.95×%d) 个）"
          % (exp["p95"], exp["total"]),
          int(d["p95LatencyMs"]) == exp["p95"], "接口 = %s" % d["p95LatencyMs"])
    check("trend 与 SQL 按天聚合的结果逐日一致（补零后仍一致）",
          api_trend(d) == exp_trend(scope),
          "接口 = %s" % json.dumps(api_trend(d), ensure_ascii=False))
    check("topQueries 的内容与顺序 == SQL 自己算的（连真库 utf8mb4 的排序规则一起验）",
          api_top(d) == exp_top(scope),
          "接口 = %s" % json.dumps(api_top(d), ensure_ascii=False))

    # 毫秒：DATETIME(3) 那一列真的存下了 .999，而不是被截成 .000
    ms = scalar("SELECT created_at FROM ai_retrieval_log WHERE id = %d;" % L4)
    check("DATETIME(3) 存得住毫秒（L4 = %s）" % ms, ms is not None and ms.endswith(".999"),
          "实际 = %s" % ms)

    # 同一秒不同毫秒的两条（L1/L2）必须落在同一天、且是两条
    same_day = scalar("SELECT COUNT(*) FROM ai_retrieval_log "
                      "WHERE id IN (%d, %d) AND DATE(created_at) = '2023-05-01';" % (L1, L2))
    check("同一秒里毫秒不同的两条被算进同一天（trend[0].requestCount 含它俩）",
          same_day == "2" and d["trend"][0]["requestCount"] == 2,
          "DB = %s，接口 trend[0] = %s" % (same_day, d["trend"][0]))

    # 跨天边界：23:59:59.999 与次日 00:00:00.000 分属两天，不是同一天
    check("23:59:59.999 与次日 00:00:00.000 分属两天（半开区间 + 按日分组）",
          d["trend"][2]["requestCount"] == 1 and d["trend"][3]["requestCount"] == 1,
          "05-03 = %s，05-04 = %s" % (d["trend"][2], d["trend"][3]))

    # 反向证明"统计完全不看 segment_ids"：L6 命中但 segment_ids 是 NULL，照样计入命中
    segnull = scalar("SELECT COUNT(*) FROM ai_retrieval_log "
                     "WHERE id = %d AND hit = 1 AND segment_ids IS NULL;" % L6)
    check("命中但 segment_ids 为 NULL 的行照样计入命中（统计不看 segment_ids）",
          segnull == "1" and d["hitRate"] > 0, "DB = %s" % segnull)


def group_c_scope_matches_list(zhangsan):
    print("\n----- C 不传 kbId：范围必须与列表接口一模一样 -----")
    st, raw, _ = call("/api/kb/stats?%s" % W_PARAMS, token=zhangsan)
    if not check("HTTP 200 / code 0", st == 200 and code_of(raw) == 0, brief(raw)):
        return
    d = data_of(raw)

    st2, raw2, _ = call("/api/kb?pageSize=100", token=zhangsan)
    top = data_of(raw2)
    visible = [row["id"] for row in (top.get("list") or [])]
    if int(top.get("total") or 0) > len(visible):
        skip("范围一致性（约 6 条）",
             "可见库超过 100 个（total=%s），一页拿不全，不敢拿它当期望值" % top.get("total"))
        return

    check("zhangsan 看得见 INTERNAL 库（%d）" % KB_INTERNAL, str(KB_INTERNAL) in visible,
          "可见 = %s" % ",".join(visible))
    check("zhangsan 看不见别人那个 PRIVATE 库（%d）" % KB_OTHERS, str(KB_OTHERS) not in visible,
          "可见 = %s" % ",".join(visible))

    scope = "(%s)" % ",".join(visible)
    exp = exp_scalars(scope)
    cov, doc_total, doc_ready = exp_doc_coverage(scope)

    check("docCoverage 与'列表返回的那批库'重算一致 = %s（%d/%d）" % (cov, doc_ready, doc_total),
          abs(float(d["docCoverage"]) - cov) < 1e-9, "接口 = %s" % d["docCoverage"])
    check("hitRate 一致 = %s" % exp["hitRate"],
          abs(float(d["hitRate"]) - exp["hitRate"]) < 1e-9, "接口 = %s" % d["hitRate"])
    check("rejectRate 一致 = %s" % exp["rejectRate"],
          abs(float(d["rejectRate"]) - exp["rejectRate"]) < 1e-9, "接口 = %s" % d["rejectRate"])
    check("avgLatencyMs 一致 = %d" % exp["avg"],
          int(d["avgLatencyMs"]) == exp["avg"], "接口 = %s" % d["avgLatencyMs"])
    check("p95LatencyMs 一致 = %d" % exp["p95"],
          int(d["p95LatencyMs"]) == exp["p95"], "接口 = %s" % d["p95LatencyMs"])
    check("trend 一致（逐日）", api_trend(d) == exp_trend(scope),
          "接口 = %s" % json.dumps(api_trend(d), ensure_ascii=False))
    check("topQueries 一致（含顺序）", api_top(d) == exp_top(scope),
          "接口 = %s" % json.dumps(api_top(d), ensure_ascii=False))

    qs = questions(d)
    check("INTERNAL 库上的检索被算进来了（%s）" % Q_INTERNAL, Q_INTERNAL in qs)
    check("别的库（PRIVATE 无授权）上的检索没被算进来（%s 不该出现）" % Q_OTHERS,
          Q_OTHERS not in qs)
    check("kb_id 为 NULL 的日志没被算进来（%s 不该出现）" % Q_NO_KB, Q_NO_KB not in qs)


def group_d_retrieve_window(zhangsan):
    """默认窗口（近 7 天）—— 2023-05 的夹具必然落在外面，正好验时间条件。"""
    print("\n----- D 默认窗口（不传 from/to）-----")
    st, raw, _ = call("/api/kb/stats?kbId=%d" % KB_PRIVATE, token=zhangsan)
    if not check("HTTP 200 / code 0", st == 200 and code_of(raw) == 0, brief(raw)):
        return
    d = data_of(raw)

    trend = d.get("trend") or []
    today = time.strftime("%Y-%m-%d")
    check("近 7 天，含今天（末点是 %s）" % today,
          len(trend) == 7 and trend[-1]["date"] == today,
          "首点 = %s，末点 = %s，长度 = %d"
          % (trend[0]["date"] if trend else "-", trend[-1]["date"] if trend else "-", len(trend)))

    check("2023-05 的夹具全部落在窗口之外（topQueries 里一条都不该有）",
          not any(q.startswith(Q_PREFIX) for q in questions(d)),
          "接口 = %s" % json.dumps(questions(d), ensure_ascii=False))

    cov, doc_total, doc_ready = exp_doc_coverage("(%d)" % KB_PRIVATE)
    check("docCoverage 不看时间窗口，默认窗口下仍是 %s" % cov,
          abs(float(d["docCoverage"]) - cov) < 1e-9, "接口 = %s" % d["docCoverage"])


def group_e_callback(zhangsan):
    """#37 真 HTTP 上报 → V4 那一列 → 默认窗口的统计里立刻查得到。"""
    print("\n----- E #37 回调写 kbId（真 HTTP + 真库）-----")
    path = "/internal/ai/callback/retrieval-log"

    st, raw, _ = call(path, "POST",
                      {"kbId": str(KB_PRIVATE), "question": Q_CALLBACK, "hit": True,
                       "rejected": False, "latencyMs": 7})
    check("不带内部密钥 → 401 / 10002", st == 401 and code_of(raw) == 10002,
          "HTTP=%s code=%s" % (st, code_of(raw)))

    st, raw, _ = call(path, "POST",
                      {"kbId": str(KB_PRIVATE), "question": Q_CALLBACK, "hit": True,
                       "rejected": False, "latencyMs": 7},
                      headers={"X-Internal-Token": INTERNAL_TOKEN})
    check("带密钥上报 → 200 / code 0", st == 200 and code_of(raw) == 0,
          "HTTP=%s code=%s %s" % (st, code_of(raw), brief(raw)))

    val = scalar("SELECT kb_id FROM ai_retrieval_log WHERE question = '%s';" % Q_CALLBACK)
    check("kbId 真的写进了 V4 那一列（不是被宽容降级吃成 NULL）",
          val == str(KB_PRIVATE), "DB 里 = %s" % val)

    st, raw, _ = call(path, "POST",
                      {"kbId": "abc", "question": Q_CALLBACK + " 坏ID", "hit": False,
                       "rejected": True, "latencyMs": 1},
                      headers={"X-Internal-Token": INTERNAL_TOKEN})
    bad = scalar("SELECT COUNT(*) FROM ai_retrieval_log "
                 "WHERE question = '%s 坏ID' AND kb_id IS NULL;" % Q_CALLBACK)
    check("kbId 非数字照收不拒、落 NULL（一条日志不该因辅助字段整条丢掉）",
          st == 200 and bad == "1", "HTTP=%s，DB = %s" % (st, bad))

    st, raw, _ = call("/api/kb/stats?kbId=%d" % KB_PRIVATE, token=zhangsan)
    d = data_of(raw)
    check("刚上报的那条立刻能在默认窗口的统计里查到",
          st == 200 and Q_CALLBACK in questions(d),
          "HTTP=%s topQueries=%s" % (st, json.dumps(questions(d), ensure_ascii=False)))
    check("它算进了命中率（hitRate = 1.0，窗口内只有这一条命中）",
          abs(float(d.get("hitRate", -1)) - 1.0) < 1e-9, "接口 = %s" % d.get("hitRate"))
    check("avgLatencyMs 就是它那 7ms", int(d.get("avgLatencyMs", -1)) == 7,
          "接口 = %s" % d.get("avgLatencyMs"))


def group_f_failures(zhangsan):
    print("\n----- F 失败码 -----")
    for name, path, want_status, want_code in [
        ("kbId 不是数字 → 400/10001", "/api/kb/stats?kbId=abc", 400, 10001),
        ("日期格式不对 → 400/10001", "/api/kb/stats?from=2023-5-1&to=2023-05-07", 400, 10001),
        ("from 晚于 to → 400/10001", "/api/kb/stats?from=2023-05-07&to=2023-05-01", 400, 10001),
        ("范围超过 366 天 → 400/10001", "/api/kb/stats?from=2020-01-01&to=2022-01-01", 400, 10001),
        ("无权/不存在都给 403/10003", "/api/kb/stats?kbId=%d" % KB_OTHERS, 403, 10003),
        ("不存在的 ID 同样 403/10003", "/api/kb/stats?kbId=99999999", 403, 10003),
    ]:
        st, raw, _ = call(path, token=zhangsan)
        check(name, st == want_status and code_of(raw) == want_code,
              "HTTP=%s code=%s %s" % (st, code_of(raw), brief(raw)))

    st, raw, _ = call("/api/kb/stats")
    check("未登录 → 401/10002", st == 401 and code_of(raw) == 10002,
          "HTTP=%s code=%s" % (st, code_of(raw)))

    st, raw, _ = call("/api/kb/%d" % KB_PRIVATE, token=zhangsan)
    check("/stats 没有被 /{id} 抢走：详情接口仍按 id 正常返回",
          st == 200 and code_of(raw) == 0 and (data_of(raw).get("name") or "").startswith(Q_PREFIX),
          "HTTP=%s code=%s" % (st, code_of(raw)))


def main():
    if not sql_ready():
        skip("全部（约 40 条）",
             "拿不到 mysql 客户端或连不上库 —— 本脚本的靶子要自己造，既不能算通过，也不该算失败")
        print("\n%s（通过 %d，失败 %d，跳过 %d）"
              % ("ALL PASS" if not _failed else "HAS FAILURES",
                 len(_passed), len(_failed), len(_skipped)))
        return 0 if not _failed else 1

    if not setup():
        print("FAIL 造不出靶子（迁移跑过没？ai_retrieval_log.kb_id 这一列在不在？）")
        teardown()
        return 2

    _, login, _ = call("/api/auth/login", "POST",
                       body={"username": "zhangsan", "password": PASSWORD})
    zhangsan = data_of(login).get("token")
    if not zhangsan:
        print("FAIL 登录失败 %s" % brief(login))
        teardown()
        return 2

    try:
        group_a_v4_migration()
        group_b_single_kb(zhangsan)
        group_c_scope_matches_list(zhangsan)
        group_d_retrieve_window(zhangsan)
        group_e_callback(zhangsan)
        group_f_failures(zhangsan)
    finally:
        teardown()
        time.sleep(0.2)
        left_log = scalar("SELECT COUNT(*) FROM ai_retrieval_log "
                          "WHERE id %s OR kb_id %s OR question LIKE %s;"
                          % (LOG_SEG, KB_SEG, LIKE_PREFIX))
        left_doc = scalar("SELECT COUNT(*) FROM kb_doc WHERE id %s OR kb_id %s;" % (DOC_SEG, KB_SEG))
        left_kb = scalar("SELECT COUNT(*) FROM kb_info WHERE id %s;" % KB_SEG)
        check("清理：靶子日志/文档/知识库都清干净了（含回调写进去的那两条雪花号行）",
              left_log == "0" and left_doc == "0" and left_kb == "0",
              "log=%s doc=%s kb=%s" % (left_log, left_doc, left_kb))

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
