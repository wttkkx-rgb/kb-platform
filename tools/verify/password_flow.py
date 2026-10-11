# -*- coding: utf-8 -*-
"""改密流程真机验证（自助改密 + 管理员重置）。

**为什么单开一个脚本**：`http_matrix.py` 是「无状态矩阵」——每条用例互不影响，
所以能对两个入口各跑一遍。改密是有**副作用**的：它会写库、会作废 token，
跑完必须还原，中途失败也必须还原。两种形态混在一个文件里，还原逻辑会缠住矩阵。

## 覆盖的两条新接口（文档里没有，是新增设计）

    PUT /api/auth/password        自助改密，须带原密码
    PUT /api/users/{id}/password  管理员重置**他人**密码，不带原密码

## 跑法

    python tools/verify/password_flow.py
    KB_SKIP_NGINX=1 python tools/verify/password_flow.py

脚本会改 admin / zhangsan / lisi 三个种子账号的密码，**跑完自动改回 `admin123456`**
（`finally` 里还原，断言失败也还原）。还原是「值」还原，不是「哈希串」还原 ——
BCrypt 每次加盐不同，哈希串必然变，别拿哈希串去对比。

## 为什么有些断言看着"多余"

- 「改密失败后原 token 仍然可用」—— 没有这条，一个把 token 也顺手作废的实现
  照样能让"失败返回 400"通过，但用户会被莫名踢出去。
- 「改密成功后**本次请求用的那个** token 也 401」—— 这是刻意语义（凭据一律作废），
  最容易被实现成"只作废其他 token"，必须钉住。
- 「管理员不能用这个接口改自己」—— 它不验原密码，允许改自己 = 偷到管理员 token
  就能把管理员密码永久改掉。
- 「非管理员调用返回 403」时故意让**目标 ID 等于登录人自己的 ID** ——
  这样如果 `@PreAuthorize` 没生效、真跑到方法体里，会先撞上"不能改自己"的 10001，
  断言就会红。用别人的 ID 是测不出鉴权是否在方法体之前执行的。
"""
import json
import os
import sys
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from http_matrix import brief, call  # noqa: E402  （共用同一份禁用代理的 call）

BACKEND = os.environ.get("KB_BACKEND", "http://127.0.0.1:8081")
NGINX = os.environ.get("KB_NGINX", "http://127.0.0.1")
SKIP_NGINX = os.environ.get("KB_SKIP_NGINX") == "1"

ADMIN = (os.environ.get("KB_ADMIN_USER", "admin"), os.environ.get("KB_ADMIN_PASS", "admin123456"))
ZHANG = (os.environ.get("KB_USER2_USER", "zhangsan"), os.environ.get("KB_USER2_PASS", "admin123456"))
LISI = (os.environ.get("KB_USER3_USER", "lisi"), os.environ.get("KB_USER3_PASS", "admin123456"))

TMP_ADMIN_PW = "AdminTmp.2026#ok"
TMP_OTHER_PW = "OtherTmp.2026#ok"

_failures = []


def check(name, ok, extra=""):
    if not ok:
        _failures.append(name)
    print("%s %s%s" % ("PASS" if ok else "FAIL", name, ("  | " + extra) if extra else ""))
    return ok


def code_of(raw):
    try:
        return json.loads(raw).get("code")
    except Exception:  # noqa: BLE001
        return None


def pair(status, raw):
    return "%s / %s" % (status, code_of(raw))


def expect(name, want_http, want_code, status, raw, also=None):
    body = json.loads(raw) if _looks_json(raw) else {}
    ok = status == want_http and body.get("code") == want_code
    extra = "" if ok else "got %s | %s" % (pair(status, raw), brief(raw))
    if ok and also:
        ok = ok and also(body)
        if not ok:
            extra = "码对但附加断言不通过 | %s" % brief(raw)
    return check(name, ok, extra)


def _looks_json(raw):
    try:
        json.loads(raw)
        return True
    except Exception:  # noqa: BLE001
        return False


def login(user, password, base=BACKEND):
    """返回 (token or None, http, raw)"""
    st, raw = call(base + "/api/auth/login", "POST", {"username": user, "password": password})
    tok = None
    if st == 200 and _looks_json(raw):
        tok = json.loads(raw)["data"]["token"]
    return tok, st, raw


def me(token, base=BACKEND):
    return call(base + "/api/auth/me", token=token)


def put_pw(path, old, new, token, base=BACKEND):
    return call(base + path, "PUT", {"oldPassword": old, "newPassword": new}, token=token)


def reset_pw(uid, new, token, base=BACKEND):
    return call(base + "/api/users/%s/password" % uid, "PUT", {"newPassword": new}, token=token)


def main():
    # 记录"动过哪些账号"，还原时只动被动过的，避免无谓的哈希变更
    touched_admin = False
    touched = {}  # uid -> username

    print("===== 0) 基线：三个种子账号都能用 admin123456 登进来 =====")
    a_tok, st, raw = login(*ADMIN)
    if a_tok is None:
        print("admin 登录失败（%s）：%s" % (pair(st, raw), brief(raw)))
        print("→ 先确认后端在跑、V3 种子用户还在、admin 密码是不是被之前的手工验证改过。")
        return 2
    z_tok, z_st, z_raw = login(*ZHANG)
    l_tok, l_st, l_raw = login(*LISI)
    check("admin 可登录", True)
    check("zhangsan 可登录", z_tok is not None, "got %s" % pair(z_st, z_raw))
    check("lisi 可登录", l_tok is not None, "got %s" % pair(l_st, l_raw))

    a_id = json.loads(call(BACKEND + "/api/auth/me", token=a_tok)[1])["data"]["id"]
    z_id = json.loads(call(BACKEND + "/api/auth/me", token=z_tok)[1])["data"]["id"]
    print("[ids] admin=%s zhangsan=%s" % (a_id, z_id))

    try:
        # ------------------------------------------------------------------
        print("\n===== 1) 自助改密 PUT /api/auth/password =====")

        st, raw = call(BACKEND + "/api/auth/password", "PUT",
                       {"oldPassword": "x", "newPassword": "y123456"})
        expect("未登录改密", 401, 10002, st, raw)

        st, raw = put_pw("/api/auth/password", "wrong-old-pw", TMP_ADMIN_PW, a_tok)
        expect("原密码错 → 400/10001", 400, 10001, st, raw,
               also=lambda b: b.get("message") == "原密码不正确")

        st, raw = me(a_tok)
        expect("  └ 失败后原 token 仍可用（没被顺手作废）", 200, 0, st, raw)

        st, raw = put_pw("/api/auth/password", ADMIN[1], ADMIN[1], a_tok)
        expect("新密码与原密码相同 → 400/10001", 400, 10001, st, raw)

        st, raw = put_pw("/api/auth/password", ADMIN[1], "12345", a_tok)
        expect("新密码过短（5 位）→ 400/10001", 400, 10001, st, raw)

        st, raw = put_pw("/api/auth/password", ADMIN[1], TMP_ADMIN_PW, a_tok)
        expect("正确原密码 → 200/0", 200, 0, st, raw)
        touched_admin = True

        st, raw = me(a_tok)
        expect("  └ 成功后【本次这个】token 也 401", 401, 10002, st, raw)

        _, st_old, raw_old = login(*ADMIN)
        expect("  └ 旧密码登不上 → 401/10002", 401, 10002, st_old, raw_old)

        a_tok, st_new, raw_new = login(ADMIN[0], TMP_ADMIN_PW)
        check("  └ 新密码能登录", a_tok is not None, "got %s" % pair(st_new, raw_new))

        # ------------------------------------------------------------------
        print("\n===== 2) 管理员重置 PUT /api/users/{id}/password =====")

        # 目标 ID 故意用"自己" —— 见文件头说明
        st, raw = reset_pw(a_id, TMP_OTHER_PW, z_tok)
        expect("非管理员（目标=自己）→ 403/10003，证明鉴权在方法体之前", 403, 10003, st, raw)

        st, raw = reset_pw(z_id, TMP_OTHER_PW, a_tok)
        expect("管理员重置他人 → 200/0", 200, 0, st, raw)
        touched[z_id] = ZHANG[0]

        st, raw = me(z_tok)
        expect("  └ 目标用户旧 token 立即 401", 401, 10002, st, raw)

        _, st_old, raw_old = login(*ZHANG)
        expect("  └ 目标用户旧密码登不上 → 401/10002", 401, 10002, st_old, raw_old)

        z_new_tok, st_new, raw_new = login(ZHANG[0], TMP_OTHER_PW)
        check("  └ 目标用户新密码能登录", z_new_tok is not None, "got %s" % pair(st_new, raw_new))
        st, raw = me(z_new_tok)
        expect("  └ 新 token 可正常访问（没被作废标记连坐）", 200, 0, st, raw)

        st, raw = reset_pw(a_id, TMP_OTHER_PW, a_tok)
        expect("管理员重置【自己】→ 400/10001", 400, 10001, st, raw,
               also=lambda b: "/api/auth/password" in (b.get("message") or ""))
        st, raw = me(a_tok)
        expect("  └ 被拒后管理员 token 仍可用、密码没被动", 200, 0, st, raw)

        st, raw = reset_pw(999999999, TMP_OTHER_PW, a_tok)
        expect("重置不存在的用户 → 404/10004", 404, 10004, st, raw)

        st, raw = reset_pw("abc", TMP_OTHER_PW, a_tok)
        expect("ID 非数字 → 400/10001", 400, 10001, st, raw)

        st, raw = reset_pw(z_id, "12345", a_tok)
        expect("新密码过短 → 400/10001", 400, 10001, st, raw)

        # ------------------------------------------------------------------
        if not SKIP_NGINX:
            print("\n===== 3) 经 nginx :80 —— 反代没吃掉状态码 =====")

            st, raw = call(NGINX + "/api/auth/password", "PUT",
                           {"oldPassword": "x", "newPassword": "y123456"})
            expect("未登录改密（经反代）", 401, 10002, st, raw)

            z_cur_tok, _, _ = login(ZHANG[0], TMP_OTHER_PW)
            st, raw = reset_pw(a_id, TMP_OTHER_PW, z_cur_tok, base=NGINX)
            expect("非管理员（经反代）", 403, 10003, st, raw)

            st, raw = reset_pw(z_id, TMP_OTHER_PW, a_tok, base=NGINX)
            expect("管理员重置他人（经反代）", 200, 0, st, raw)

            st, raw = me(z_cur_tok)
            expect("  └ 经反代改密后目标 token 也 401", 401, 10002, st, raw)

        # ------------------------------------------------------------------
        print("\n===== 4) 还原 =====")

    finally:
        print("\n----- 还原种子密码 -----")
        # admin：自助改回（需要当前密码）
        if touched_admin:
            tok, st, raw = login(ADMIN[0], TMP_ADMIN_PW)
            if tok:
                st, raw = put_pw("/api/auth/password", TMP_ADMIN_PW, ADMIN[1], tok)
                print("admin 改回 %s → %s" % (ADMIN[1], pair(st, raw)))
            else:
                print("!! admin 用临时密码登录失败：%s —— 需要手工改库" % pair(st, raw))
        # 其他账号：管理员重置回去
        tok, st, raw = login(ADMIN[0], ADMIN[1])
        for uid, uname in touched.items():
            if tok:
                st, raw = reset_pw(uid, ADMIN[1], tok)
                print("%s(id=%s) 改回 %s → %s" % (uname, uid, ADMIN[1], pair(st, raw)))
            else:
                print("!! 管理员登录失败，无法还原 %s：%s" % (uname, pair(st, raw)))

    print("\n===== 5) 收尾自检：三个账号都应该能用 admin123456 登录 =====")
    ok_all = True
    for user, _ in (ADMIN, ZHANG, LISI):
        tok, st, raw = login(user, ADMIN[1])
        good = tok is not None
        ok_all = ok_all and good
        check("  %s 登录" % user, good, "got %s | %s" % (pair(st, raw), brief(raw)))
    if not ok_all:
        print("!! 有账号没还原成功，请手工核对 sys_user 表")

    print("\n%s（失败 %d）" % ("ALL PASS" if not _failures else "HAS FAILURES", len(_failures)))
    for f in _failures:
        print("  - %s" % f)
    return 1 if _failures else 0


if __name__ == "__main__":
    sys.exit(main())
