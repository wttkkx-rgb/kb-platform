# -*- coding: utf-8 -*-
"""知识库 CRUD 真机验证（文档 §3.3.1 ~ §3.3.5）。

**为什么单元测试之外还要跑一遍**：`KbCrudWebTest` 走的是 H2（`MODE=MySQL`），
覆盖得了拼接出来的 SQL 与权限判定，但**覆盖不了 MySQL 特有的行为**，至少这三条：

  1. `updated_at` 的 `ON UPDATE CURRENT_TIMESTAMP(3)` 到底有没有生效
     —— 这正是本次给 `KbInfo.updatedAt` 加 `updateStrategy = NEVER` 要修的东西，
     H2 对 ON UPDATE 的支持与 MySQL 不一致，只能在这里验。
  2. 真库上的 `utf8mb4_0900_ai_ci` 排序规则（`LIKE '人事'` 这类中文匹配）。
  3. 真库上的逻辑删除 + 手写 SQL 是否真的没漏条件（H2 也一样，但真库更容易发现）。

## 跑法

    # 先确保 kb-java（8081）在跑；nginx 在跑就会连它一起验
    python tools/verify/kb_crud.py
    KB_SKIP_NGINX=1 python tools/verify/kb_crud.py

## 会动数据库，但跑完会清干净

脚本自己建的知识库全部通过接口 `DELETE ...?force=true` 删掉（这是被认可的删除路径），
不直接删表。为了让"库内有文档"和"部门授权"这两类场景可验，会用 mysql 客户端
插两行测试数据（kb_doc / kb_grant）—— 它们挂在自己建的库上，随库一起被级联清掉。
结尾会核对 `kb_info / kb_grant / kb_doc / kb_doc_segment` 四张表回到 0 行。

**没装 mysql 客户端时不会假装通过**：依赖 SQL 的那几条会打印 SKIP 并计入跳过数，
结尾把跳过条数写出来。所以"全绿 + 跳过 N"要看清楚 N。
"""
import json
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from http_matrix import brief, call  # noqa: E402  （共用同一份禁用代理的 call）

BACKEND = os.environ.get("KB_BACKEND", "http://127.0.0.1:8081")
NGINX = os.environ.get("KB_NGINX", "http://127.0.0.1")
SKIP_NGINX = os.environ.get("KB_SKIP_NGINX") == "1"

PASSWORD = os.environ.get("KB_ADMIN_PASS", "admin123456")
ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")

MYSQL = os.environ.get("KB_MYSQL", "D:/MySQL/Server/bin/mysql.exe")
DB = os.environ.get("KB_DB", "kb_platform")
DB_USER = os.environ.get("KB_DB_USER", "root")
DB_PASS = os.environ.get("KB_DB_PASS", "1234")

_failed = []
_skipped = []
# 本次验证建出来的知识库，元素是 (id, 建它的账号)。清理时用**建它的那个账号**去删 ——
# admin 是 KB_ADMIN 但对别人的 PRIVATE 库没有 MANAGE，用 admin 去删会撞 10003。
_created_kb_ids = []


# ----------------------------------------------------------------------
# 基础设施
# ----------------------------------------------------------------------

def check(name, ok, extra=""):
    if not ok:
        _failed.append(name)
    print("%s %s%s" % ("PASS" if ok else "FAIL", name, ("  | " + extra) if extra else ""))
    return ok


def skip(name, why):
    _skipped.append(name)
    print("SKIP %s  | %s" % (name, why))


def code_of(raw):
    try:
        return json.loads(raw).get("code")
    except Exception:  # noqa: BLE001
        return None


def data_of(raw):
    try:
        return json.loads(raw).get("data")
    except Exception:  # noqa: BLE001
        return None


def pair(status, raw):
    return "HTTP=%s code=%s" % (status, code_of(raw))


def expect(name, want_http, want_code, status, raw):
    ok = status == want_http and code_of(raw) == want_code
    return check(name, ok, "" if ok else "%s | %s" % (pair(status, raw), brief(raw)))


def login(user, base=BACKEND):
    st, raw = call(base + "/api/auth/login", "POST",
                   {"username": user, "password": PASSWORD})
    if st != 200:
        print("登录失败 %s：%s %s" % (user, pair(st, raw), brief(raw)))
        return None
    return data_of(raw)["token"]


def jd(obj):
    return json.dumps(obj, ensure_ascii=False)


def port_open(base):
    """探测 base 这个地址（http://host:port）的端口通不通。

    用它而不是直接发请求，是为了把"nginx 没起"和"接口返回了错的状态码"区分开：
    前者该 SKIP（环境问题），后者该 FAIL（代码问题）。混在一起报 FAIL 会让人去查代码。
    """
    from urllib.parse import urlparse
    import socket
    parsed = urlparse(base)
    host = parsed.hostname or "127.0.0.1"
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    s = socket.socket()
    s.settimeout(0.6)
    try:
        return s.connect_ex((host, port)) == 0
    finally:
        s.close()


# ----------------------------------------------------------------------
# mysql 客户端（只有用到时才碰）
# ----------------------------------------------------------------------

_sql_ok = None


def sql_ready():
    global _sql_ok
    if _sql_ok is None:
        if not os.path.exists(MYSQL):
            _sql_ok = False
        else:
            rc = sql("SELECT 1;")
            _sql_ok = rc is not None
    return _sql_ok


def sql(statements, as_lines=True):
    """跑一段 SQL。失败返回 None（不抛异常，让调用方决定是 SKIP 还是 FAIL）。"""
    try:
        r = subprocess.run(
            [MYSQL, "-u" + DB_USER, "-p" + DB_PASS, "--default-character-set=utf8mb4",
             "-N", "-B", DB, "-e", statements],
            capture_output=True)
    except Exception:  # noqa: BLE001
        return None
    if r.returncode != 0:
        print("   [mysql] %s" % r.stderr.decode("utf-8", "replace").strip()[:200])
        return None
    out = r.stdout.decode("utf-8", "replace")
    return [l for l in out.splitlines() if l.strip()] if as_lines else out


def scalar(statement):
    lines = sql(statement)
    if not lines:
        return None
    return lines[0].split("\t")[0]


# ----------------------------------------------------------------------
# 主体
# ----------------------------------------------------------------------

def main():
    print("===== 0) 基线：三个种子账号登录 =====")
    admin = login(ADMIN_USER)
    if admin is None:
        print("→ 先确认后端在跑（8081）、V3 种子用户在、密码没被改过。")
        return 2
    zhangsan = login("zhangsan")
    lisi = login("lisi")
    check("admin 可登录", True)
    check("zhangsan 可登录", zhangsan is not None)
    check("lisi 可登录", lisi is not None)
    if not (zhangsan and lisi):
        return 2

    print("\n===== 1) 未登录 / 参数层 =====")
    expect("未登录访问列表", 401, 10002, *call(BACKEND + "/api/kb"))
    expect("未登录建库", 401, 10002,
           *call(BACKEND + "/api/kb", "POST", {"name": "不该被建出来的库"}))
    expect("ID 非数字", 400, 10001, *call(BACKEND + "/api/kb/abc", token=admin))
    expect("库不存在", 404, 10004, *call(BACKEND + "/api/kb/99999999", token=admin))

    # ------------------------------------------------------------------
    print("\n===== 2) 建库：默认值与唯一性 =====")

    st, raw = call(BACKEND + "/api/kb", "POST",
                   {"name": "验证-内部公告库", "description": "真机验证用，跑完会删",
                    "visibility": "INTERNAL"}, token=lisi)
    # 【必须让 **别人** 来建这个 INTERNAL 库】admin 是 KB_ADMIN，很容易顺手用 admin 建，
    # 但那样 admin 就成了 owner，而 owner 天然有 MANAGE —— 于是"INTERNAL 不给 MANAGE"
    # 那条断言会因为 owner 身份先成立而永远绿，测不出任何东西。
    # 第一版脚本就是这么写的，拿到 200 才发现（H2 那边没这个坑，因为种子库里 9001 的 owner 是 lisi）。
    expect("建 INTERNAL 库（由 lisi 建，好让 admin 只是'能读'的旁路人）", 200, 0, st, raw)
    kb_internal = data_of(raw)["id"]
    _created_kb_ids.append((kb_internal, "lisi"))

    st, raw = call(BACKEND + "/api/kb", "POST",
                   {"name": "验证-研发私有库", "description": "真机验证用，跑完会删"}, token=zhangsan)
    expect("建 PRIVATE 库（只传名称，验默认值）", 200, 0, st, raw)
    kb_rd = data_of(raw)["id"]
    _created_kb_ids.append((kb_rd, "zhangsan"))

    st, raw = call(BACKEND + "/api/kb/" + kb_rd, token=zhangsan)
    detail = data_of(raw) or {}
    ok = (st == 200
          and detail.get("visibility") == "PRIVATE"
          and detail.get("chunkSize") == 500
          and detail.get("chunkOverlap") == 75
          and detail.get("docCount") == 0
          and detail.get("ownerName") == "张三")
    check("默认值：PRIVATE / 500 / 75 / docCount=0 / ownerName=张三", ok,
          "" if ok else str(detail)[:200])
    import re
    check("自动生成的 code 符合 ^kb_[a-z0-9]{8}$",
          bool(re.match(r"^kb_[a-z0-9]{8}$", detail.get("code") or "")),
          "实际 code=%s" % detail.get("code"))

    expect("重名 → 20001（HTTP 200）", 200, 20001,
           *call(BACKEND + "/api/kb", "POST", {"name": "验证-内部公告库"}, token=lisi))
    expect("名称过短 → 10001", 400, 10001,
           *call(BACKEND + "/api/kb", "POST", {"name": "x"}, token=admin))
    expect("chunkOverlap ≥ chunkSize → 10001", 400, 10001,
           *call(BACKEND + "/api/kb", "POST",
                 {"name": "验证-切片参数非法", "chunkSize": 200, "chunkOverlap": 200}, token=admin))
    expect("visibility 非法 → 10001", 400, 10001,
           *call(BACKEND + "/api/kb", "POST",
                 {"name": "验证-可见性非法", "visibility": "PUBLIC"}, token=admin))

    # ------------------------------------------------------------------
    print("\n===== 3) 列表与可见性 =====")

    st, raw = call(BACKEND + "/api/kb?pageSize=100", token=admin)
    body = raw
    ok = (st == 200
          and ('"id":"%s"' % kb_internal) in body
          and ('"id":"%s"' % kb_rd) not in body)
    check("admin 能看到 INTERNAL 库、看不到 zhangsan 的 PRIVATE 库", ok,
          "" if ok else brief(raw))

    st, raw = call(BACKEND + "/api/kb/%s" % kb_rd, token=admin)
    expect("admin 看 zhangsan 的 PRIVATE 库详情 → 10003", 403, 10003, st, raw)

    st, raw = call(BACKEND + "/api/kb/%s" % kb_rd, token=zhangsan)
    expect("owner 看自己的库详情", 200, 0, st, raw)

    st, raw = call(BACKEND + "/api/kb?visibility=INTERNAL&pageSize=100", token=zhangsan)
    ok = st == 200 and ('"id":"%s"' % kb_internal) in raw and ('"id":"%s"' % kb_rd) not in raw
    check("visibility=INTERNAL 过滤（中文/UTF-8 链路上真库）", ok, "" if ok else brief(raw))

    st, raw = call(BACKEND + "/api/kb?keyword=" + urllib.parse.quote("公告") + "&pageSize=100",
                   token=admin)
    ok = st == 200 and ('"id":"%s"' % kb_internal) in raw
    check("keyword 匹配中文名称", ok, "" if ok else brief(raw))

    expect("pageSize 超上限 → 10001", 400, 10001,
           *call(BACKEND + "/api/kb?pageSize=101", token=admin))

    # ------------------------------------------------------------------
    print("\n===== 4) 编辑：MANAGE 边界 + updated_at 必须真的往前走 =====")

    before = None
    if sql_ready():
        before = scalar("SELECT updated_at FROM kb_info WHERE id = %s;" % kb_rd)

    st, raw = call(BACKEND + "/api/kb/%s" % kb_rd, "PUT",
                   {"description": "第一次修改"}, token=zhangsan)
    expect("owner 改自己的库", 200, 0, st, raw)
    check("  └ 返回体里带 needReindex 字段", '"needReindex"' in raw, brief(raw))

    st, raw = call(BACKEND + "/api/kb/%s" % kb_internal, "PUT",
                   {"description": "admin 想改 lisi 名下的 INTERNAL 库"}, token=admin)
    expect("INTERNAL 只给 READ、不给 MANAGE（admin 改不动）", 403, 10003, st, raw)

    # updated_at 是 MySQL 的 ON UPDATE 行为，只能在真库上验
    if before is not None:
        after = scalar("SELECT updated_at FROM kb_info WHERE id = %s;" % kb_rd)
        check("编辑后 updated_at 变化（ON UPDATE 生效 / updateStrategy=NEVER 正确）",
              after is not None and after != before,
              "before=%s after=%s" % (before, after))
        # 列表按 updated_at 倒序，这个字段不动的话刚改过的库会沉底
    else:
        skip("编辑后 updated_at 变化", "拿不到 mysql 客户端或查询失败")

    # ------------------------------------------------------------------
    print("\n===== 5) 文档统计与 20002 =====")

    if sql_ready():
        sql("INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, status, chunk_count,"
            " uploaded_by) VALUES (9990001, %s, '验证用文档', 'verify.pdf', 'pdf', 'READY', 7, 1);"
            % kb_rd)
        sql("INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, status, chunk_count,"
            " uploaded_by) VALUES (9990002, %s, '验证用待解析', 'verify2.docx', 'docx',"
            " 'PENDING', 0, 1);" % kb_rd)
        sql("INSERT INTO kb_doc_segment (id, doc_id, kb_id, chunk_index, index_version)"
            " VALUES (9991001, 9990001, %s, 0, 1);" % kb_rd)

        st, raw = call(BACKEND + "/api/kb/%s" % kb_rd, token=zhangsan)
        d = data_of(raw) or {}
        ok = (st == 200 and d.get("docCount") == 2 and d.get("readyCount") == 1
              and d.get("chunkCount") == 7)
        check("统计：docCount=2 / readyCount=1 / chunkCount=7（SUM 而非数行）", ok,
              "" if ok else str(d)[:200])

        expect("库内有文档 + 没传 force → 20002（HTTP 200）", 200, 20002,
               *call(BACKEND + "/api/kb/%s" % kb_rd, "DELETE", token=zhangsan))
        still = scalar("SELECT COUNT(*) FROM kb_info WHERE id = %s AND deleted = 0;" % kb_rd)
        check("  └ 被拒后库还在", still == "1", "count=%s" % still)
    else:
        skip("文档统计与 20002", "拿不到 mysql 客户端")

    # ------------------------------------------------------------------
    print("\n===== 6) 部门授权（需要往 kb_grant 插一行）=====")

    if sql_ready():
        sql("INSERT INTO kb_grant (id, kb_id, subject_type, subject_id, perm_level,"
            " include_sub_dept, granted_by) VALUES (9995001, %s, 'DEPT', 1000, 'READ', 1, 1);"
            % kb_rd)
        st, raw = call(BACKEND + "/api/kb?pageSize=100", token=admin)
        ok = st == 200 and ('"id":"%s"' % kb_rd) in raw
        check("挂到 DEPT 1000（含子部门）后 admin 能看到 zhangsan 的 PRIVATE 库", ok,
              "" if ok else brief(raw))

        st, raw = call(BACKEND + "/api/kb/%s" % kb_rd, "PUT",
                       {"description": "只被授了 READ，改不动"}, token=admin)
        expect("  └ 但只授了 READ，仍然改不动 → 10003", 403, 10003, st, raw)

        # 这条授权是临时夹具，用完必须撤掉。
        # 不撤的话，下面第 7 节那条"经反代的越权详情"就永远返回 200 ——
        # 因为 admin 此刻已经**合法**能读 kb_rd 了，断言会变成空转（第一轮就报 FAIL 暴露了这点）。
        sql("DELETE FROM kb_grant WHERE id = 9995001;")
        st, raw = call(BACKEND + "/api/kb/%s" % kb_rd, token=admin)
        expect("  └ 撤掉授权后 admin 又读不到了（回到 10003）", 403, 10003, st, raw)
    else:
        skip("部门授权可见性", "拿不到 mysql 客户端")

    # ------------------------------------------------------------------
    print("\n===== 7) 经 nginx :80 =====")
    if SKIP_NGINX:
        skip("nginx 入口", "KB_SKIP_NGINX=1")
    elif not port_open(NGINX):
        # 明确报 SKIP 而不是 FAIL：nginx 没起是环境问题，不是被验的代码有问题。
        # 但也不能悄悄跳过 —— 结尾会把跳过条数打出来，免得"全绿"被误读成"两个入口都验过了"。
        skip("nginx 入口（3 条）", "连不上 %s —— nginx 没在跑？%s" % (NGINX, "启动：nginx/nginx.cmd start"))
    else:
        expect("未登录列表（经反代）", 401, 10002, *call(NGINX + "/api/kb"))
        st, raw = call(NGINX + "/api/kb/%s" % kb_rd, token=zhangsan)
        expect("owner 看详情（经反代）", 200, 0, st, raw)
        st, raw = call(NGINX + "/api/kb/%s" % kb_rd, token=admin)
        expect("越权详情（经反代）", 403, 10003, st, raw)

    # ------------------------------------------------------------------
    print("\n===== 8) 清理：用接口 force 删掉自己建的库，再物理清掉测试行 =====")
    tokens = {"admin": admin, "zhangsan": zhangsan, "lisi": lisi}
    for kid, owner in _created_kb_ids:
        st, raw = call(BACKEND + "/api/kb/%s?force=true" % kid, "DELETE", token=tokens[owner])
        check("force 删除 %s（由 %s 执行）" % (kid, owner), st == 200 and code_of(raw) == 0,
              "" if st == 200 and code_of(raw) == 0 else "%s | %s" % (pair(st, raw), brief(raw)))

    if sql_ready():
        # force 删除是**逻辑**删除，行还在（deleted=1）——这是设计如此，不是没删干净。
        # 所以先按 deleted=0 断言"业务上已不可见"，再把本次造的行物理删掉，
        # 让库回到验证开始前的样子（那时候这四张表都是 0 行）。
        still_visible = {}
        for t in ("kb_info", "kb_grant", "kb_doc", "kb_doc_segment"):
            still_visible[t] = scalar("SELECT COUNT(*) FROM %s WHERE deleted = 0;" % t)
        check("删除后业务上已不可见（deleted=0 计数全为 0）",
              all(v == "0" for v in still_visible.values()), str(still_visible))

        purge_ids = ",".join(str(k) for k, _ in _created_kb_ids) or "0"
        sql("DELETE FROM kb_doc_segment WHERE kb_id IN (%s);" % purge_ids)
        sql("DELETE FROM kb_doc WHERE kb_id IN (%s);" % purge_ids)
        sql("DELETE FROM kb_grant WHERE kb_id IN (%s);" % purge_ids)
        sql("DELETE FROM kb_info WHERE id IN (%s);" % purge_ids)

        left = {}
        for t in ("kb_info", "kb_grant", "kb_doc", "kb_doc_segment"):
            left[t] = scalar("SELECT COUNT(*) FROM %s;" % t)
        check("四张 kb 相关表回到 0 行（连逻辑删除的行也物理清掉了）",
              all(v == "0" for v in left.values()), str(left))
    else:
        skip("核对清理结果", "拿不到 mysql 客户端")

    print("\n%s（失败 %d，跳过 %d）"
          % ("ALL PASS" if not _failed else "HAS FAILURES", len(_failed), len(_skipped)))
    for f in _failed:
        print("  FAIL: %s" % f)
    for s in _skipped:
        print("  SKIP: %s" % s)
    return 1 if _failed else 0


if __name__ == "__main__":
    sys.exit(main())
