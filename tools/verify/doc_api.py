#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：/api/doc 的五个接口跑在**真 MySQL** 上时是什么行为。

为什么单开一个脚本，而不是并进 kb_crud.py：
    kb_crud.py 管的是知识库本身（/api/kb），它的结尾会断言 kb_doc 回到 0 行。
    文档域的接口需要自己的靶子文档与两个知识库，塞进去会让那条"0 行"断言没法维持。
    两者的清理范围也天然不同。

它验证的六组事情

    A. 列表：权限过滤、三种排序、status/keyword 过滤**在真库上**（排序规则是
       utf8mb4_0900_ai_ci，和 H2 不完全一样）结果是否与预期一致
    B. ★ 详情里的 extra_meta：真库这一列是 **JSON 类型**，读出来是 MySQL 规范化
       之后的文本（`{"k": 1}`，键和值之间多一个空格），不是原样写进去的那串。
       H2 里这列退化成 VARCHAR，所以"JSON 列真的收得下、也能原样取回"只有这里能验。
    C. 状态接口的 ETag / 304，以及**只有 index_version 变**时校验器也必须变
    D. ★ 重建索引：两样前置（{@code dept_id} / {@code oss_key}）缺一样就拒绝，而且
       **在动任何数据之前**拒绝；两样都在时真的走到投递，投递失败必须**补偿退回旧版**
       而不是标 FAILED。resetForReindex 与 restoreAfterFailedReindex 都是手写 UPDATE、
       SET 里刻意不含 updated_at，MySQL 的 ON UPDATE CURRENT_TIMESTAMP(3) 会不会真的
       把它推前 —— H2 对 ON UPDATE 的支持与 MySQL 不一致，**这几条是本脚本存在的主要理由**
    E. 删除：逻辑删主表（切片表已在 V7 删掉，"物理删切片"这回事没有了）；非终态 30003
    F. 权限：只授 READ 的人不能删/重建（绕过前端直打接口也过不去）

【本脚本为什么故意让重建索引失败】重建成功需要三样：两样前置 + 一个真能读到的源文件
+ 有人接这个任务（kb-ai）。本脚本的前提只有 MySQL 与 Java 两个进程，所以它把 D1 的
oss_key 指向一个**不存在的文件** —— `fetchableUrl` 会先确认文件在，于是必然投递失败。
这不是偷懒：**补偿那条路径本来就极难验**（要制造"Python 已受理但 Java 要回滚"的时机），
而这里用一次不存在的文件就能稳定走到它。真正"重建成功 → 旧引用失效"的验收在
`doc_upload.py` 的 J 组，那边有真 kb-ai、真文件、真版本号。

环境变量
    KB_APP      后端直连地址，默认 http://127.0.0.1:8081
    KB_DB_*     见 lib/sqlcli.py

依赖：本机 MySQL + 后端进程。**会动数据库，但自建自清** ——
造两个知识库（99100000001/99100000002）与六行文档（9910000000001~、
9910000000011），跑完按 id 段 DELETE 掉并核对真的没了。
id 都是 13 位，雪花号是 19 位，撞不上。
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
from lib.sqlcli import sql, sql_ready  # noqa: E402  （共用同一份 mysql 客户端）

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("KB_ADMIN_PASS", "admin123456")

# ---- 靶子 id 段（13 位）--------------------------------------------------
KB_A = 99100000001          # owner = 1(admin)，PRIVATE；zhangsan 被授 READ
KB_B = 99100000002          # owner = 2(zhangsan)，PRIVATE；admin 看不见
D1 = 9910000000001          # READY，可选字段全给，extra_meta 是 JSON
D2 = 9910000000002          # READY，size 最小 / created 最早 / updated 居中
D3 = 9910000000003          # READY，size 居中 / created 居中 / updated 最早
D4 = 9910000000004          # FAILED，终态，可删
D5 = 9910000000005          # PENDING，非终态
D6 = 9910000000011          # 挂在 KB_B 上，admin 在列表里不该看到它
# 【原来这里还有 SEG = (9910000000021, 9910000000022, 9910000000023)】
# 2026-10-19 删掉了：kb_doc_segment 那张表在 V7 里 DROP，所以"插三行切片再断言它被
# 物理删掉"这件事已经不成立了 —— 留着只会让 setup() 整段 SQL 失败。
GRANT_ID = 9910000000031

TITLE_PREFIX = "真机验证"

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
    internal_gate.py 在这上面栽过一次（打印出 `['9001']` 而不是四个值）。
    """
    lines = sql(statement)
    if not lines:
        return None
    return lines[0].split("\t")


def call(path, method="GET", body=None, token=None, headers=None, raw_path=None):
    """返回 (status, body_text, response_headers)。非 2xx 不抛异常 —— 要断言的就是状态码。"""
    url = API_BASE + (raw_path if raw_path is not None else path)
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


def pair(status, raw):
    return "HTTP=%s code=%s" % (status, (as_json(raw) or {}).get("code"))


def arg(kb_id=None, **kwargs):
    """拼查询串。中文 keyword 必须 percent-encode。"""
    params = {}
    if kb_id is not None:
        params["kbId"] = str(kb_id)
    for k, v in kwargs.items():
        if v is not None:
            params[k] = str(v)
    if not params:
        return "/api/doc"
    return "/api/doc?" + urllib.parse.urlencode(params)


def ids_of(raw):
    return [d.get("id") for d in (data_of(raw).get("list") or [])]


def hget(hdrs, name):
    """按名字取响应头，大小写不敏感。

    HTTP 头名是不区分大小写的，但 `dict(resp.headers)` 保留的是**服务端发来的原样大小写**，
    直接 `hdrs.get("ETag")` 一旦哪天 Tomcat/Spring 换成别的写法就静默取到 None，
    而"没拿到 ETag"和"ETag 算错了"在断言里都会表现成同一条红 —— 排查成本差很远。
    """
    for k, v in (hdrs or {}).items():
        if k.lower() == name.lower():
            return v
    return None


def total_of(raw):
    return data_of(raw).get("total")


# ----------------------------------------------------------------------
# 夹具
# ----------------------------------------------------------------------

def setup():
    teardown()
    sql("INSERT INTO kb_info (id, name, code, visibility, chunk_size, chunk_overlap, owner_id)"
        " VALUES (%d, '真机验证-文档接口库A', 'verify_doc_api_a', 'PRIVATE', 500, 75, 1);" % KB_A)
    sql("INSERT INTO kb_info (id, name, code, visibility, chunk_size, chunk_overlap, owner_id)"
        " VALUES (%d, '真机验证-文档接口库B', 'verify_doc_api_b', 'PRIVATE', 500, 75, 2);" % KB_B)
    # zhangsan(2) 对库 A 只有 READ —— 用来验"能读不能写"
    sql("INSERT INTO kb_grant (id, kb_id, subject_type, subject_id, perm_level, include_sub_dept,"
        " granted_by) VALUES (%d, %d, 'USER', 2, 'READ', 1, 1);" % (GRANT_ID, KB_A))
    sql(
        "INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, file_size, status, chunk_count,"
        " index_version, error_message, page_count, ocr, heading_path_count, tags, extra_meta,"
        " uploaded_by, created_at, updated_at) VALUES"
        " (%d, %d, '%s-合同模板', 'contract_real.pdf', 'pdf', 300, 'READY', 5, 1, NULL, 12, 1, 7,"
        "  'a,b', '{\"k\": 1}', 1, '2026-02-03 10:00:00', '2026-02-06 10:00:00'),"
        " (%d, %d, '%s-报销说明', 'expense_real.md', 'md', 100, 'READY', 2, 1, NULL, NULL, 0, 0,"
        "  NULL, NULL, 1, '2026-02-01 10:00:00', '2026-02-05 10:00:00'),"
        " (%d, %d, '%s-考勤制度', 'attend_real.docx', 'docx', 200, 'READY', 3, 1, NULL, NULL, 0, 0,"
        "  NULL, NULL, 1, '2026-02-02 10:00:00', '2026-02-04 10:00:00'),"
        " (%d, %d, '%s-损坏文件', 'broken_real.txt', 'txt', 500, 'FAILED', 0, 1,"
        "  '解析失败：文件损坏', NULL, 0, 0, NULL, NULL, 1, '2026-02-04 10:00:00', '2026-02-04 10:00:00'),"
        " (%d, %d, '%s-排队中的', 'queued_real.pdf', 'pdf', 400, 'PENDING', 0, 1, NULL, NULL, 0, 0,"
        "  NULL, NULL, 1, '2026-02-05 10:00:00', '2026-02-05 10:00:00'),"
        " (%d, %d, '%s-别人的库', 'hidden_real.pdf', 'pdf', 700, 'READY', 1, 1, NULL, NULL, 0, 0,"
        "  NULL, NULL, 2, '2026-02-07 10:00:00', '2026-02-07 10:00:00');"
        % (D1, KB_A, TITLE_PREFIX, D2, KB_A, TITLE_PREFIX, D3, KB_A, TITLE_PREFIX,
           D4, KB_A, TITLE_PREFIX, D5, KB_A, TITLE_PREFIX, D6, KB_B, TITLE_PREFIX))
    # 【V6 之后重建索引要两样前置：dept_id 与 oss_key】用三条 UPDATE 补，而不是塞进
    # 上面那个大 INSERT：那个 INSERT 的列名与占位符已经一一对齐，动它有错位风险，
    # 而"串列"在真库上表现为某一行字段全是别的值 —— 比直接报错难查得多。
    #   D1 两样都有，但 oss_key 指向一个**不存在**的文件（故意的，见 group_d_reindex）
    #   D2 有部门没源文件 → 用来区分两道校验是分开的（拒绝理由必须是"源文件"）
    #   D3 没有部门（V6 之前的历史文档）→ 验"没部门就拒绝，且状态一个字不动"
    #
    # ★ 每条 UPDATE 都必须**把 updated_at 显式写回原值**（2026-10-20 踩的坑）：
    #   kb_doc.updated_at 是 ON UPDATE CURRENT_TIMESTAMP(3)，SET 里不出现这一列时
    #   MySQL 会自动把它推成"现在"。而下面 A/B 组的排序断言全靠种子里那几个固定的
    #   时间（02-01 / 02-05 / 02-06 …）—— 被推成今天以后，排序断言就会红，
    #   红的现象是"列表次序不对"，跟"加了两列"看起来毫无关系。
    sql("UPDATE kb_doc SET dept_id = 1001, oss_key = 'verify_doc_api/contract_real.pdf',"
        " updated_at = '2026-02-06 10:00:00' WHERE id = %d;" % D1)
    sql("UPDATE kb_doc SET dept_id = 1001, updated_at = '2026-02-05 10:00:00'"
        " WHERE id = %d;" % D2)
    row = cells("SELECT COUNT(*) FROM kb_doc WHERE kb_id IN (%d, %d);" % (KB_A, KB_B))
    return row is not None and row[0] == "6"


def teardown():
    # 只有 kb_doc 要清 —— 原来这里还有一句删 kb_doc_segment，表在 V7 删掉了。
    # ★ "表没了但脚本还在用"这类残留**不会让脚本失败**：sql() 只把 mysql 的报错打到
    #   屏幕上、返回 None，跑完整轮照样可以全绿。所以删表时必须连脚本一起搜一遍 ——
    #   否则留下的是一句安静的 `[mysql] Table ... doesn't exist` 和一张没清干净的库。
    sql("DELETE FROM kb_doc WHERE id BETWEEN 9910000000001 AND 9910000000099;")
    sql("DELETE FROM kb_grant WHERE kb_id IN (%d, %d);" % (KB_A, KB_B))
    sql("DELETE FROM kb_info WHERE id IN (%d, %d);" % (KB_A, KB_B))


def doc_cells(doc_id, columns):
    return cells("SELECT %s FROM kb_doc WHERE id = %d;" % (columns, doc_id))


# ----------------------------------------------------------------------
# 各组
# ----------------------------------------------------------------------

def group_a_list(admin, zhangsan):
    st, raw, _ = call(arg(kb_id=KB_A, pageSize=100), token=admin)
    check("列表：admin 看自己的库 → 200 且 5 行", st == 200 and total_of(raw) == 5,
          pair(st, raw))

    # 不加 status 过滤就是 5 行：D4=500 > D5=400 > D1=300 > D3=200 > D2=100
    st, raw, _ = call(arg(kb_id=KB_A, sortBy="fileSize", order="desc", pageSize=100), token=admin)
    check("排序：fileSize desc → 500 > 400 > 300 > 200 > 100",
          st == 200 and ids_of(raw) == [str(D4), str(D5), str(D1), str(D3), str(D2)],
          "实际 %s" % ids_of(raw))

    st, raw, _ = call(arg(kb_id=KB_A, sortBy="createdAt", order="asc", pageSize=100), token=admin)
    check("排序：createdAt asc → D2 < D3 < D1 < D4 < D5",
          st == 200 and ids_of(raw) == [str(D2), str(D3), str(D1), str(D4), str(D5)],
          "实际 %s" % ids_of(raw))

    # ★ 夹具里 created_at 两两不同，而 updated_at 刻意留了两组并列
    # （D3/D4 都是 02-04、D2/D5 都是 02-05）。
    # 并列时靠 ORDER BY 末尾那句 `, d.id DESC` 兜底 —— 少了它翻页会重复或漏行。
    # 这里把兜底**方向**也钉住：并列的两行里 id 大的排在前。
    st, raw, _ = call(arg(kb_id=KB_A, sortBy="updatedAt", order="asc", pageSize=100), token=admin)
    check("排序：updatedAt asc → 02-04(D4,D3) < 02-05(D5,D2) < 02-06(D1)，"
          "并列组内按 id DESC 兜底（次序与 createdAt 明显不同，证明确实换列了）",
          st == 200 and ids_of(raw) == [str(D4), str(D3), str(D5), str(D2), str(D1)],
          "实际 %s" % ids_of(raw))

    st, raw, _ = call(arg(kb_id=KB_A, keyword=TITLE_PREFIX, status="FAILED"), token=admin)
    check("过滤：status=FAILED → 只剩 D4", st == 200 and ids_of(raw) == [str(D4)], pair(st, raw))

    # keyword 只匹配 title，不匹配 file_name —— 真库上用的是 utf8mb4 的 LIKE，
    # 这一条同时验了"中文能搜到"和"文件名搜不到"
    st, raw, _ = call(arg(kb_id=KB_A, keyword="expense_real"), token=admin)
    check("过滤：keyword 不匹配 file_name（按 'expense_real' 搜 → 0 行）",
          st == 200 and total_of(raw) == 0, "实际 total=%r" % total_of(raw))

    st, raw, _ = call(arg(kb_id=KB_A, keyword=TITLE_PREFIX), token=admin)
    check("过滤：中文 keyword 在真库上能搜到 5 行（utf8mb4 排序规则下）",
          st == 200 and total_of(raw) == 5, "实际 total=%r" % total_of(raw))

    st, raw, _ = call(arg(sortBy="id"), token=admin)
    check("参数：sortBy=id 不在白名单 → 400 + 10001", st == 400 and (as_json(raw) or {}).get("code") == 10001,
          pair(st, raw))

    st, raw, _ = call(arg(kb_id=KB_B), token=admin)
    check("权限：admin 打别人的私有库 → 403 + 10003（不是空列表）",
          st == 403 and (as_json(raw) or {}).get("code") == 10003, pair(st, raw))

    st, raw, _ = call("/api/doc?pageSize=100", token=admin)
    check("权限：不传 kbId 的列表里，别人的库那行一行都不出现",
          st == 200 and str(D6) not in [i for i in ids_of(raw)], "实际 %s" % ids_of(raw))

    st, raw, _ = call("/api/doc")
    check("权限：匿名 → 401 + 10002（安全层先于 MVC）",
          st == 401 and (as_json(raw) or {}).get("code") == 10002, pair(st, raw))

    st, raw, _ = call(arg(kb_id=KB_A, pageSize=100), token=zhangsan)
    check("权限：被授 READ 的 zhangsan 能看库 A", st == 200 and total_of(raw) == 5, pair(st, raw))


def group_b_detail_json(admin):
    st, raw, _ = call("/api/doc/%d" % D1, token=admin)
    check("详情：200 且字段齐全", st == 200 and (as_json(raw) or {}).get("code") == 0, pair(st, raw))
    data = data_of(raw)
    check("详情：19 个位置参数没传错序（fileSize=300 / pageCount=12 / ocr=true / headingPathCount=7）",
          data.get("fileSize") == 300 and data.get("pageCount") == 12
          and data.get("ocr") is True and data.get("headingPathCount") == 7,
          "实际 %s" % {k: data.get(k) for k in ("fileSize", "pageCount", "ocr", "headingPathCount")})

    # ★ 这一条是本组的重点：真库的 extra_meta 是 JSON 列，
    # MySQL 取回来是规范化过的文本（键与值之间有空格），而不是原样写进去的那串。
    meta = data.get("extraMeta")
    parsed = None
    try:
        parsed = json.loads(meta) if isinstance(meta, str) else None
    except Exception:  # noqa: BLE001
        parsed = None
    check("★ 详情：extraMeta 是 JSON 列的文本，能被反序列化回 {\"k\": 1}"
          "（H2 里那列是 VARCHAR，取回来的是原样字符串）",
          parsed == {"k": 1}, "实际 %r" % meta)

    check("详情：不下发 ossKey / oss_key", "oss" not in raw.lower(), "响应里出现了 oss")

    st, raw, _ = call("/api/doc/9910000099999", token=admin)
    check("详情：不存在的文档 → 404 + 10004",
          st == 404 and (as_json(raw) or {}).get("code") == 10004, pair(st, raw))


def group_c_etag(admin, zhangsan):
    st, raw, hdrs = call("/api/doc/%d/status" % D1, token=admin)
    etag = hget(hdrs, "ETag")
    check("状态：200 + progress=100 + finished=true",
          st == 200 and data_of(raw).get("progress") == 100 and data_of(raw).get("finished") is True,
          pair(st, raw))
    check("状态：带 ETag（弱校验器）与 Cache-Control: no-cache",
          bool(etag) and etag.startswith('W/"') and hget(hdrs, "Cache-Control") == "no-cache",
          "ETag=%r Cache-Control=%r" % (etag, hget(hdrs, "Cache-Control")))

    if etag:
        st, raw, _ = call("/api/doc/%d/status" % D1, token=admin, headers={"If-None-Match": etag})
        check("状态：条件请求命中 → 304 且响应体为空",
              st == 304 and raw == "", "HTTP=%s body=%r" % (st, raw[:80]))
    else:
        skip("状态：条件请求 304", "没拿到 ETag")

    # ★ 只有 index_version 变（状态与切片数都不动）—— 用 D2 做，别和 D1 的重建串起来
    before_row = doc_cells(D2, "status, chunk_count, index_version")
    _, _, hdrs_before = call("/api/doc/%d/status" % D2, token=admin)
    etag_before = hget(hdrs_before, "ETag")
    sql("UPDATE kb_doc SET index_version = 9 WHERE id = %d;" % D2)
    _, _, hdrs_after = call("/api/doc/%d/status" % D2, token=admin)
    after_row = doc_cells(D2, "status, chunk_count, index_version")
    check("★ 状态：只有 index_version 变了，ETag 也必须变",
          bool(etag_before) and etag_before != hget(hdrs_after, "ETag"),
          "%r -> %r（行 %s -> %s）" % (etag_before, hget(hdrs_after, "ETag"), before_row, after_row))

    if etag_before:
        st, _, _ = call("/api/doc/%d/status" % D2, token=admin, headers={"If-None-Match": etag_before})
        check("★ 状态：版本变了之后旧校验器不再命中 304",
              st == 200, "HTTP=%s（ETag 里去掉 indexVersion 这里就会是 304）" % st)

    sql("UPDATE kb_doc SET index_version = 1 WHERE id = %d;" % D2)

    st, raw, _ = call("/api/doc/%d/status" % D6, token=admin)
    check("状态：看别人库里的文档 → 403 + 10003",
          st == 403 and (as_json(raw) or {}).get("code") == 10003, pair(st, raw))

    st, raw, _ = call("/api/doc/%d" % D1, method="DELETE", token=zhangsan)
    check("权限：只授 READ 的 zhangsan 删文档 → 403 + 10003", st == 403, pair(st, raw))


def group_d_reindex(admin):
    # ---- 0. V6 加的那两列，在**这个真库**上真的存在吗 ----
    # 迁移只在真库跑一次，而 H2 那份 schema 是手写的，两边可以各自成立。
    # 取不到这两列时，下面几条会以"重建被拒 30003"的形式红 —— 理由却是错的，
    # 所以先单独把"列在、值对"这一条钉住。
    cols = doc_cells(D1, "dept_id, oss_key") or []
    check("重建：真库 kb_doc 已有 dept_id，且 D1 的两样前置都在（V6 真落到了这个库）",
          len(cols) >= 2 and cols[0] == "1001"
          and cols[1] == "verify_doc_api/contract_real.pdf",
          "dept_id=%s oss_key=%s" % (cols[0] if cols else "?",
                                     cols[1] if len(cols) > 1 else "?"))

    before = doc_cells(D1, "status, chunk_count, index_version, error_message, updated_at")
    check("重建：前置条件（D1 是 READY v1、chunk_count=5、无失败原因）",
          before is not None and before[0] == "READY" and before[2] == "1"
          and before[3] == "NULL", "行=%s" % before)

    # ---- 1. 两样前置缺一样就拒绝，而且**数据一个字不动** ----
    # 顺序不能换：先把状态推成 PENDING 再发现"没法投递"，文档就卡死了 ——
    # guardNotBusy 只放行终态，用户连重试都点不了。所以这里断言的靶子是
    # "被拒之后那一行与之前**完全相同**"，不是"报了个 30003"。
    d3_before = doc_cells(D3, "status, index_version, chunk_count")
    st, raw, _ = call("/api/doc/%d/reindex" % D3, method="POST", body={}, token=admin)
    payload = as_json(raw) or {}
    msg = payload.get("message") or ""
    check("重建：没有 dept_id 的历史文档 → 30003，且明说要重新上传",
          payload.get("code") == 30003 and "部门" in msg,
          "%s msg=%s" % (pair(st, raw), msg))
    check("★ 重建：被拒之后 D3 的 status / index_version / chunk_count 全都没动",
          doc_cells(D3, "status, index_version, chunk_count") == d3_before,
          "%s -> %s" % (d3_before, doc_cells(D3, "status, index_version, chunk_count")))

    # D2 有部门、没源文件 —— 这条不是重复："两道校验分开"只有两条**不同理由**的 30003
    # 才能证明。只验一条的话，一个把两种拒绝写成同一句兜底话的实现也能过。
    st, raw, _ = call("/api/doc/%d/reindex" % D2, method="POST", body={}, token=admin)
    payload = as_json(raw) or {}
    msg = payload.get("message") or ""
    check("重建：有部门但没有源文件 → 30003，理由是「源文件」（两道校验是分开的）",
          payload.get("code") == 30003 and "源文件" in msg,
          "%s msg=%s" % (pair(st, raw), msg))

    # ---- 2. 两样都在 → 真的往下走到投递 ----
    # D1 的 oss_key 指向一个**不存在**的文件（setup 里故意这么写），而
    # LocalDiskStorage#fetchableUrl 会先确认文件在（"不确定的东西不要发出去"），
    # 于是投递必然失败 —— 这就是本脚本能稳定验到"补偿"的办法。
    st, raw, _ = call("/api/doc/%d/reindex" % D1, method="POST", body={}, token=admin)
    payload = as_json(raw) or {}
    check("重建：源文件读不到 → 50002（业务码，HTTP 仍是 200）",
          payload.get("code") == 50002, pair(st, raw))

    after = doc_cells(D1, "status, chunk_count, index_version, error_message, updated_at")
    check("★ 重建：投递失败后补偿退回 READY / v1 / chunk_count=5"
          "（不是标 FAILED，也不是卡在 PENDING）",
          after is not None and after[0] == "READY" and after[2] == "1" and after[1] == "5",
          "行=%s" % after)

    # ★★ 本脚本最重要的一条：resetForReindex 与 restoreAfterFailedReindex 都是手写
    # UPDATE，<set> 里都刻意不列 updated_at，于是 MySQL 的 ON UPDATE
    # CURRENT_TIMESTAMP(3) 真的会把它推前。H2 对 ON UPDATE 的支持与 MySQL 不一致，
    # 这条**只能在真库上验** —— 也正是这个脚本存在的主要理由。
    check("★ 重建：真库上 updated_at 真的被推前了（ON UPDATE CURRENT_TIMESTAMP 生效）",
          before is not None and after is not None and before[4] != after[4]
          and after[4] > before[4], "%s -> %s" % (before[4] if before else None,
                                                 after[4] if after else None))

    # 补偿是不是"看起来退回去了、其实卡在非终态"？只有再点一次才知道。
    # 靶子写成"这一次仍然走完整条路（还是 50002）" —— 一个卡在 PENDING 的实现
    # 会回 30003，一个标了 FAILED 的实现会回 200 + PENDING，两种都过不去。
    st, raw, _ = call("/api/doc/%d/reindex" % D1, method="POST", body={}, token=admin)
    again = doc_cells(D1, "status, index_version")
    check("★ 重建：补偿之后还能再点（不是卡在 PENDING 谁都点不动）",
          (as_json(raw) or {}).get("code") == 50002 and again == ["READY", "1"],
          "%s 行=%s" % (pair(st, raw), again))

    st, raw, _ = call("/api/doc/%d/reindex" % D5, method="POST", body={}, token=admin)
    check("重建：PENDING 的文档 → 30003", (as_json(raw) or {}).get("code") == 30003, pair(st, raw))

    st, raw, _ = call("/api/doc/9910000099999/reindex", method="POST", body={}, token=admin)
    check("重建：不存在的文档 → 404 + 10004",
          st == 404 and (as_json(raw) or {}).get("code") == 10004, pair(st, raw))


def group_e_delete(admin):
    st, raw, _ = call("/api/doc/%d" % D5, method="DELETE", token=admin)
    check("删除：非终态（PENDING）→ 30003", (as_json(raw) or {}).get("code") == 30003, pair(st, raw))
    check("删除：被拒之后 deleted 仍是 0",
          doc_cells(D5, "deleted") == ["0"], "实际 %s" % doc_cells(D5, "deleted"))

    st, raw, _ = call("/api/doc/%d" % D4, method="DELETE", token=admin)
    check("删除：FAILED（终态）→ 200 + code 0", st == 200 and (as_json(raw) or {}).get("code") == 0,
          pair(st, raw))
    check("删除：真库上主表是逻辑删除（deleted=1，行还在）",
          doc_cells(D4, "deleted") == ["1"], "实际 %s" % doc_cells(D4, "deleted"))
    # 【原来这里还有一条"切片行是物理删除"】2026-10-19 删掉了，原因有两层：
    #   1. kb_doc_segment 在 V7 里 DROP，这条 SQL 本身跑不动；
    #   2. 更要紧的是**它的语义没了** —— Java 侧不再存切片，删文档时清的是 kb-ai 里
    #      那份副本（POST /ai/purge，AfterCommit 之后调用）。这件事在本脚本里根本验不到：
    #      本脚本的前提是"只有 MySQL + Java"，没有 kb-ai 可以数。
    #   现在的靶子在 doc_upload.py 的 F2 / G3：直接开 kb-ai 的 sqlite 数切片。

    st, raw, _ = call(arg(kb_id=KB_A, keyword=TITLE_PREFIX), token=admin)
    check("删除：删掉的行不再出现在列表里（总数 5 → 4）",
          st == 200 and total_of(raw) == 4, "实际 total=%r" % total_of(raw))

    st, raw, _ = call("/api/doc/9910000099999", method="DELETE", token=admin)
    check("删除：不存在的文档 → 404 + 10004",
          st == 404 and (as_json(raw) or {}).get("code") == 10004, pair(st, raw))


def main():
    print("===== 真机：%s =====" % API_BASE)

    st, body, _ = call("/actuator/health")
    if st != 200:
        print("FAIL 后端没起来：GET /actuator/health -> %s %s" % (st, body[:200]))
        return 2
    print("PASS 后端在跑（/actuator/health -> 200）")

    if not sql_ready():
        skip("全部（约 30 条）",
             "拿不到 mysql 客户端或连不上库 —— 本脚本的靶子要自己造，既不能算通过，也不该算失败")
        print("\n%s（通过 %d，失败 %d，跳过 %d）"
              % ("ALL PASS" if not _failed else "HAS FAILURES",
                 len(_passed), len(_failed), len(_skipped)))
        return 0 if not _failed else 1

    if not setup():
        print("FAIL 造不出靶子（表结构不对？）")
        teardown()
        return 2

    st, login, _ = call("/api/auth/login", method="POST",
                        body={"username": ADMIN_USER, "password": ADMIN_PASS})
    admin = data_of(login).get("token")
    st2, login2, _ = call("/api/auth/login", method="POST",
                          body={"username": "zhangsan", "password": ADMIN_PASS})
    zhangsan = data_of(login2).get("token")
    if not admin or not zhangsan:
        print("FAIL 登录失败 admin=%s zhangsan=%s" % (login[:120], login2[:120]))
        teardown()
        return 2

    try:
        print("\n----- A 列表 -----")
        group_a_list(admin, zhangsan)
        print("\n----- B 详情（JSON 列）-----")
        group_b_detail_json(admin)
        print("\n----- C 状态 / ETag -----")
        group_c_etag(admin, zhangsan)
        print("\n----- D 重建索引（真库独有半条）-----")
        group_d_reindex(admin)
        print("\n----- E 删除 -----")
        group_e_delete(admin)
    finally:
        teardown()
        left_kb = cells("SELECT COUNT(*) FROM kb_info WHERE id IN (%d, %d);" % (KB_A, KB_B))
        left_doc = cells("SELECT COUNT(*) FROM kb_doc WHERE id BETWEEN 9910000000001 AND 9910000000099;")
        left_grant = cells("SELECT COUNT(*) FROM kb_grant WHERE kb_id IN (%d, %d);" % (KB_A, KB_B))
        # 三张表，不是四张：切片表在 V7 删了。断言里少一张并不会让"没清干净"漏过去 ——
        # 真正的清理由是"这几张表都是 0 行"，而切片已经不在这几张表里。
        check("清理：靶子库/文档/授权都清干净了（kb_crud.py 结尾会断言 kb_doc 是 0 行）",
              left_kb[0] == "0" and left_doc[0] == "0" and left_grant[0] == "0",
              "kb=%s doc=%s grant=%s" % (left_kb, left_doc, left_grant))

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
