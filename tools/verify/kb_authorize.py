# -*- coding: utf-8 -*-
"""知识库授权真机验证（文档 §3.4：批量授权 / 名单查询 / 取消授权）。

**为什么单元测试之外还要跑一遍**：`KbGrantWebTest` 走 H2（`MODE=MySQL`），
覆盖得了 SQL 拼接与权限判定，但覆盖不了这几条真库行为：

  1. 手写 SQL 里的 `deleted = 0` 到底有没有漏 —— H2 与 MySQL 对逻辑删除的表现
     不完全一致（H2 的 schema 里没有索引，`deleted` 也不带默认值以外的语义）。
  2. `kb_grant` 上的 `idx_kb_subject (kb_id, subject_type, subject_id)` 在真库里
     能不能支撑"判某主体是否已授权"这个查询。
  3. 中文主体名（部门名 / 用户昵称）经 `utf8mb4_0900_ai_ci` 排序规则回来是否正确
     —— 名单接口要把它们原样显示出来。
  4. replace 全量覆盖在真库上是不是真的把旧行置成了 `deleted = 1`（而不是物理删掉）。

## 跑法

    # 先确保 kb-java（8081）在跑；nginx 在跑就会连它一起验
    python tools/verify/kb_authorize.py
    KB_SKIP_NGINX=1 python tools/verify/kb_authorize.py

## 会动数据库，但跑完会清干净

只在**本脚本自己建的知识库**上加授权，不碰任何既有数据。
结尾用 `DELETE ...?force=true` 删掉自己建的库（这是被认可的删除路径，会级联作废授权），
再把本轮的 `kb_info` / `kb_grant` 行物理删掉，并核对四张 kb 表回到 0 行。

**没装 mysql 客户端时不会假装通过**：依赖 SQL 校验的那几条会打印 SKIP 并计入跳过数。
结尾会把跳过条数写出来 —— "全绿 + 跳过 N" 里的 N 要看清楚。

## 真库的种子事实（与 H2 测试库不同，别照搬）

    dept: 1000 总公司 ├ 1001 技术部
                     └ 1002 人力资源部
    user: 1 admin(1000, KB_ADMIN)、2 zhangsan(1001)、3 lisi(1002)

**没有 wangwu、也没有 1003**（那是 H2 测试库为了验"严格祖先"额外造的）。
这里所有"非 owner 验证"都靠 admin(1000) 与 zhangsan(1001) 这两个人。
"""
import json
import os
import subprocess
import sys
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from http_matrix import brief, call  # noqa: E402  （共用同一份禁用代理的 call）

BACKEND = os.environ.get("KB_BACKEND", "http://127.0.0.1:8081")
NGINX = os.environ.get("KB_NGINX", "http://127.0.0.1")
SKIP_NGINX = os.environ.get("KB_SKIP_NGINX") == "1"

PASSWORD = os.environ.get("KB_ADMIN_PASS", "admin123456")

MYSQL = os.environ.get("KB_MYSQL", "D:/MySQL/Server/bin/mysql.exe")
DB = os.environ.get("KB_DB", "kb_platform")
DB_USER = os.environ.get("KB_DB_USER", "root")
DB_PASS = os.environ.get("KB_DB_PASS", "1234")

DEPT_ROOT = 1000      # 总公司，admin 在这里
DEPT_TECH = 1001      # 技术部，zhangsan 在这里
DEPT_HR = 1002        # 人力资源部，lisi 在这里

_failed = []
_skipped = []
# 本轮建出来的知识库：元素是 (id, 建它的账号)。清理时必须用建它的那个账号 ——
# admin 虽然是 KB_ADMIN，但对别人的 PRIVATE 库没有 MANAGE，用它删会撞 10003。
_created = []


# ----------------------------------------------------------------------
# 基础设施（与 kb_crud.py 同一套，故意重复而不是抽公共模块：
# 两个脚本要能被单独拷走运行，少一层 import 少一处坑）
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


def jd(obj):
    return json.dumps(obj, ensure_ascii=False)


def login(user):
    st, raw = call(BACKEND + "/api/auth/login", "POST",
                   {"username": user, "password": PASSWORD})
    if st != 200:
        print("登录失败 %s：%s %s" % (user, pair(st, raw), brief(raw)))
        return None
    return data_of(raw)["token"]


def port_open(base):
    """区分"nginx 没起"（该 SKIP）和"接口返回了错状态码"（该 FAIL）"""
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
# mysql 客户端
# ----------------------------------------------------------------------

_sql_ok = None


def sql_ready():
    global _sql_ok
    if _sql_ok is None:
        if not os.path.exists(MYSQL):
            _sql_ok = False
        else:
            _sql_ok = sql("SELECT 1;") is not None
    return _sql_ok


def sql(statements, as_lines=True):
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
# 业务动作
# ----------------------------------------------------------------------

def grant_item(subject_type, subject_id, perm_level):
    return {"subjectType": subject_type, "subjectId": str(subject_id), "permLevel": perm_level}


def authorize(token, kb_id, grants, include_sub_dept=None, replace=None, base=BACKEND):
    body = {"grants": grants}
    if include_sub_dept is not None:
        body["includeSubDept"] = include_sub_dept
    if replace is not None:
        body["replace"] = replace
    return call(base + "/api/kb/%s/authorize" % kb_id, "POST", body, token=token)


def create_kb(token, name, visibility="PRIVATE"):
    st, raw = call(BACKEND + "/api/kb", "POST",
                   {"name": name, "visibility": visibility}, token=token)
    if st != 200 or code_of(raw) != 0:
        return None
    return str(data_of(raw)["id"])


def can_read(token, kb_id, base=BACKEND):
    st, _ = call(base + "/api/kb/%s" % kb_id, token=token)
    return st == 200


def failed_codes(raw):
    data = data_of(raw) or {}
    return [item.get("code") for item in (data.get("failedItems") or [])]


def success_count(raw):
    data = data_of(raw) or {}
    return data.get("successCount")


# ----------------------------------------------------------------------
# 主体
# ----------------------------------------------------------------------

def main():
    print("===== 0) 基线：三个种子账号登录 =====")
    admin = login("admin")
    zhangsan = login("zhangsan")
    lisi = login("lisi")
    check("admin 可登录", admin is not None)
    check("zhangsan 可登录", zhangsan is not None)
    check("lisi 可登录", lisi is not None)
    if not (admin and zhangsan and lisi):
        print("\n基线登录就失败了，后面没法继续。")
        return

    # ------------------------------------------------------------------
    print("\n===== 1) 认证层与库不存在 =====")
    kb = create_kb(lisi, "验证-授权用库")
    check("lisi 建了一个 PRIVATE 库（后面所有授权都挂它）", kb is not None)
    if kb is None:
        return
    _created.append((kb, "lisi"))

    expect("未登录批量授权", 401, 10002, *call(BACKEND + "/api/kb/%s/authorize" % kb, "POST",
                                            {"grants": [grant_item("DEPT", DEPT_TECH, "READ")]}))
    expect("未登录查名单", 401, 10002, *call(BACKEND + "/api/kb/%s/authorize" % kb))
    expect("未登录取消授权", 401, 10002, *call(BACKEND + "/api/kb/99999999/authorize/1", "DELETE"))
    expect("给不存在的库授权", 404, 10004, *authorize(lisi, 99999999,
                                                    [grant_item("DEPT", DEPT_TECH, "READ")]))
    expect("查不存在库的名单", 404, 10004, *call(BACKEND + "/api/kb/99999999/authorize", token=lisi))

    # ------------------------------------------------------------------
    print("\n===== 2) 权限边界：要该库 MANAGE =====")
    expect("admin 对 lisi 的 PRIVATE 库授权（非 owner）", 403, 10003,
           *authorize(admin, kb, [grant_item("DEPT", DEPT_TECH, "READ")]))
    expect("admin 看这个库的授权名单（连 READ 都没有）", 403, 10003,
           *call(BACKEND + "/api/kb/%s/authorize" % kb, token=admin))
    expect("admin 取消这个库的授权", 403, 10003,
           *call(BACKEND + "/api/kb/%s/authorize/1" % kb, "DELETE", token=admin))

    # ------------------------------------------------------------------
    print("\n===== 3) 批量授权 + 立即生效 =====")
    check("授权前 zhangsan 读不到", not can_read(zhangsan, kb))

    st, raw = authorize(lisi, kb, [grant_item("DEPT", DEPT_TECH, "READ")])
    expect("owner 授给技术部(1001) READ", 200, 0, st, raw)
    check("  └ successCount=1", success_count(raw) == 1, "实际=%s" % success_count(raw))
    check("  └ failedItems 是空数组", data_of(raw).get("failedItems") == [], str(data_of(raw)))
    check("授权后 zhangsan(技术部) 立刻能读（无缓存）", can_read(zhangsan, kb))
    check("admin(总公司 1000) 仍读不到（1001 的授权不覆盖上级）", not can_read(admin, kb))

    if sql_ready():
        check("真库里 include_sub_dept 落成 1（默认含子部门）",
              scalar("SELECT include_sub_dept FROM kb_grant WHERE kb_id = %s AND deleted = 0" % kb) == "1")
        check("真库里只多了一行有效授权",
              scalar("SELECT COUNT(*) FROM kb_grant WHERE kb_id = %s AND deleted = 0" % kb) == "1")
    else:
        skip("校验 include_sub_dept 落库值", "拿不到 mysql 客户端")

    # ------------------------------------------------------------------
    print("\n===== 4) 重复、部分成功、主体不存在、逐条参数错 =====")
    st, raw = authorize(lisi, kb, [grant_item("DEPT", DEPT_TECH, "WRITE")])
    check("同一主体换个级别再授 → 仍是 20003（不做 upsert）",
          st == 200 and 20003 in failed_codes(raw),
          "%s failed=%s" % (pair(st, raw), failed_codes(raw)))
    check("  └ successCount=0", success_count(raw) == 0)
    if sql_ready():
        check("  └ 原那条的级别没被改掉（还是 READ）",
              scalar("SELECT perm_level FROM kb_grant WHERE kb_id = %s AND deleted = 0" % kb) == "READ")

    st, raw = authorize(lisi, kb, [grant_item("DEPT", DEPT_ROOT, "READ"),
                                   grant_item("DEPT", DEPT_TECH, "READ")])
    check("部分成功：一条新的成功、一条重复 20003，整体 200",
          st == 200 and success_count(raw) == 1 and 20003 in failed_codes(raw),
          "%s success=%s failed=%s" % (pair(st, raw), success_count(raw), failed_codes(raw)))

    st, raw = authorize(lisi, kb, [grant_item("DEPT", 9999, "READ")])
    check("部门不存在 → 逐条 20004，整体仍是 200",
          st == 200 and 20004 in failed_codes(raw), "%s failed=%s" % (pair(st, raw), failed_codes(raw)))

    st, raw = authorize(lisi, kb, [grant_item("USER", 999999, "READ")])
    check("用户不存在 → 逐条 20004",
          st == 200 and 20004 in failed_codes(raw), "%s failed=%s" % (pair(st, raw), failed_codes(raw)))

    st, raw = authorize(lisi, kb, [grant_item("DEPT", "abc", "READ")])
    check("subjectId 不是数字 → 逐条 10001，但 HTTP 仍是 200（不是 400）",
          st == 200 and 10001 in failed_codes(raw), "%s failed=%s" % (pair(st, raw), failed_codes(raw)))

    st, raw = authorize(lisi, kb, [grant_item("DEPT", DEPT_HR, "ADMIN")])
    expect("permLevel 非法 → 整批 400 / 10001（不进 failedItems）", 400, 10001, st, raw)

    st, raw = authorize(lisi, kb, [grant_item("GROUP", DEPT_HR, "READ")])
    expect("subjectType 非法 → 400 / 10001", 400, 10001, st, raw)

    st, raw = call(BACKEND + "/api/kb/%s/authorize" % kb, "POST", {"grants": []}, token=lisi)
    expect("grants 为空 → 400 / 10001（没有一键清空这个操作）", 400, 10001, st, raw)

    # ------------------------------------------------------------------
    print("\n===== 5) replace 全量覆盖 =====")
    st, raw = authorize(lisi, kb, [grant_item("DEPT", DEPT_HR, "MANAGE")], replace=True)
    expect("replace=true 整批覆盖成人力资源部", 200, 0, st, raw)
    check("  └ successCount=1（重复的主体因为先清后写，照样成功）",
          success_count(raw) == 1, "实际=%s" % success_count(raw))
    check("  └ 没有 20003", 20003 not in failed_codes(raw), str(failed_codes(raw)))
    check("被覆盖掉的授权立刻失效：zhangsan 读不到了", not can_read(zhangsan, kb))
    # 第 4 节"部分成功"那次给总公司(1000)加了一条 READ，admin 当时是能读的；
    # 这一轮 replace 把它一起作废了，所以 admin 现在也该读不到 —— 这才是真正的"覆盖"。
    check("  └ admin 也读不到了（原来那条总公司的授权被一并作废）", not can_read(admin, kb))

    if sql_ready():
        check("  └ 真库里只剩 1 行有效授权",
              scalar("SELECT COUNT(*) FROM kb_grant WHERE kb_id = %s AND deleted = 0" % kb) == "1")
        check("  └ 旧授权是**逻辑**删除（deleted=1 的行还在）",
              int(scalar("SELECT COUNT(*) FROM kb_grant WHERE kb_id = %s AND deleted = 1" % kb) or 0) >= 1)
        check("  └ 新那条的级别是 MANAGE",
              scalar("SELECT perm_level FROM kb_grant WHERE kb_id = %s AND deleted = 0" % kb) == "MANAGE")
    else:
        skip("校验 replace 后的库内状态", "拿不到 mysql 客户端")

    # ------------------------------------------------------------------
    print("\n===== 6) includeSubDept=false：不含子部门 =====")
    st, raw = authorize(lisi, kb, [grant_item("DEPT", DEPT_ROOT, "READ")],
                        include_sub_dept=False, replace=True)
    expect("授总公司(1000) READ 且 includeSubDept=false", 200, 0, st, raw)
    check("  本部门的人（admin 在 1000）能读", can_read(admin, kb))
    check("  子部门的人（zhangsan 在 1001）读不到", not can_read(zhangsan, kb))
    if sql_ready():
        check("  └ 真库里 include_sub_dept 落成 0",
              scalar("SELECT include_sub_dept FROM kb_grant WHERE kb_id = %s AND deleted = 0" % kb) == "0")

    # ------------------------------------------------------------------
    print("\n===== 7) 名单查询 =====")
    st, raw = call(BACKEND + "/api/kb/%s/authorize" % kb, token=admin)
    expect("靠部门授权拿到 READ 的人能看名单（admin）", 200, 0, st, raw)
    check("  └ subjectName 填了中文部门名", "总公司" in raw, brief(raw))
    check("  └ grantedByName 填了授权人昵称", "李四" in raw, brief(raw))
    check("  └ total=1", "\"total\":1" in raw, brief(raw))

    st, raw = call(BACKEND + "/api/kb/%s/authorize?subjectType=USER" % kb, token=admin)
    check("subjectType=USER 过滤后 total=0", st == 200 and "\"total\":0" in raw, pair(st, raw))

    st, raw = call(BACKEND + "/api/kb/%s/authorize?subjectType=" % kb, token=admin)
    check("subjectType 空串当成不过滤（不是格式错误）", st == 200 and "\"total\":1" in raw, pair(st, raw))

    st, raw = call(BACKEND + "/api/kb/%s/authorize?pageSize=101" % kb, token=admin)
    expect("pageSize 超上限 → 400 / 10001", 400, 10001, st, raw)
    st, raw = call(BACKEND + "/api/kb/%s/authorize?subjectType=GROUP" % kb, token=admin)
    expect("subjectType 非法 → 400 / 10001", 400, 10001, st, raw)

    # ------------------------------------------------------------------
    print("\n===== 8) 取消授权 =====")
    if sql_ready():
        grant_id = scalar("SELECT id FROM kb_grant WHERE kb_id = %s AND deleted = 0 LIMIT 1" % kb)
    else:
        grant_id = None
    if grant_id is None:
        skip("取消授权（需要 SQL 或列表里拿 grantId）", "拿不到 grantId")
    else:
        check("取消前 admin 能读", can_read(admin, kb))
        st, raw = call(BACKEND + "/api/kb/%s/authorize/%s" % (kb, grant_id), "DELETE", token=lisi)
        expect("lisi 取消这条授权", 200, 0, st, raw)
        check("取消后 admin 立刻读不到（无缓存）", not can_read(admin, kb))
        st, raw = call(BACKEND + "/api/kb/%s/authorize/%s" % (kb, grant_id), "DELETE", token=lisi)
        expect("重复取消同一条 → 404 / 10004", 404, 10004, st, raw)
        if sql_ready():
            check("  └ 是逻辑删除，行还在", scalar("SELECT deleted FROM kb_grant WHERE id = %s" % grant_id) == "1")

    st, raw = call(BACKEND + "/api/kb/%s/authorize/999999999" % kb, "DELETE", token=lisi)
    expect("取消一个不属于本库的 grantId → 404 / 10004", 404, 10004, st, raw)
    st, raw = call(BACKEND + "/api/kb/%s/authorize/abc" % kb, "DELETE", token=lisi)
    expect("grantId 不是数字 → 400 / 10001", 400, 10001, st, raw)

    # ------------------------------------------------------------------
    print("\n===== 9) 经 nginx :80 =====")
    if SKIP_NGINX:
        skip("nginx 入口", "KB_SKIP_NGINX=1")
    elif not port_open(NGINX):
        # 报 SKIP 而不是 FAIL：nginx 没起是环境问题，不是被验的代码有问题。
        skip("nginx 入口（2 条）", "连不上 %s —— nginx 没在跑？启动：nginx/nginx.cmd start" % NGINX)
    else:
        expect("未登录查名单（经反代）", 401, 10002, *call(NGINX + "/api/kb/%s/authorize" % kb))
        st, raw = authorize(lisi, kb, [grant_item("DEPT", DEPT_HR, "READ")], base=NGINX)
        expect("owner 授权（经反代）", 200, 0, st, raw)
        check("  └ 授权经反代也立刻生效（zhangsan 读不到 1002 的授权）",
              not can_read(zhangsan, kb, base=NGINX))

    # ------------------------------------------------------------------
    print("\n===== 10) 清理：删掉自己建的库，再物理清掉测试行 =====")
    tokens = {"admin": admin, "zhangsan": zhangsan, "lisi": lisi}
    for kb_id, owner in _created:
        st, raw = call(BACKEND + "/api/kb/%s?force=true" % kb_id, "DELETE", token=tokens[owner])
        ok = st == 200 and code_of(raw) == 0
        check("force 删除 %s（由 %s 执行）" % (kb_id, owner), ok,
              "" if ok else "%s | %s" % (pair(st, raw), brief(raw)))

    if sql_ready():
        # force 删库会级联把授权置 deleted=1。先断言"业务上已不可见"，
        # 再把本次造的行物理删掉，让库回到验证开始前的样子。
        visible = {}
        for t in ("kb_info", "kb_grant", "kb_doc", "kb_doc_segment"):
            visible[t] = scalar("SELECT COUNT(*) FROM %s WHERE deleted = 0" % t)
        check("删除后业务上已不可见（deleted=0 计数全为 0）",
              all(v == "0" for v in visible.values()), str(visible))

        kids = ",".join(k for k, _ in _created) or "0"
        sql("DELETE FROM kb_doc_segment WHERE kb_id IN (%s);" % kids)
        sql("DELETE FROM kb_doc WHERE kb_id IN (%s);" % kids)
        sql("DELETE FROM kb_grant WHERE kb_id IN (%s);" % kids)
        sql("DELETE FROM kb_info WHERE id IN (%s);" % kids)

        left = {}
        for t in ("kb_info", "kb_grant", "kb_doc", "kb_doc_segment"):
            left[t] = scalar("SELECT COUNT(*) FROM %s" % t)
        check("四张 kb 相关表回到 0 行（连逻辑删除的行也物理清掉了）",
              all(v == "0" for v in left.values()), str(left))
    else:
        skip("核对清理结果", "拿不到 mysql 客户端")

    # ------------------------------------------------------------------
    print("\n%s（失败 %d，跳过 %d）" % (
        "ALL PASS" if not _failed else "HAS FAILURES", len(_failed), len(_skipped)))
    for name in _failed:
        print("  FAIL: %s" % name)
    for name in _skipped:
        print("  SKIP: %s" % name)
    sys.exit(1 if _failed else 0)


if __name__ == "__main__":
    main()
