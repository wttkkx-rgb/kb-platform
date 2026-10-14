#!/usr/bin/env python3
"""真机验收：/internal/** 的共享密钥闸门（后端一层 + nginx 一层）。

为什么单开一个脚本，而不是并进 http_matrix.py：
    http_matrix.py 关心的是"/api/** 的 9 条契约在直连与经 nginx 时是否一致"，
    而这里关心的是"**另一条路径**在两层上分别是什么行为"——
    /internal/** 经 nginx 必须 404（网关禁止外网暴露），直连后端才是 401/放行。
    两者叠在一起会让人误以为 /internal/** 也属于"对外接口"。

它验证的四件事
    1. 直连后端：不带 X-Internal-Token → 401 + 业务码 10002 + 响应体与 /api/** 同构
    2. 直连后端：密钥错 → 也可以 401（不区分"没带"和"带错"）
    3. 直连后端：拿一个**合法的用户 JWT** 打内部接口 → 仍然 401（文档 §1.2：两套体系隔离）
    4. 密钥正确 → 不再是 401（当前是 404，因为 #36/#37 的 Controller 属于 Step 2 还没实现）
    5. 经 nginx（80）：/internal/** 一律 404，请求根本没到后端
    6. 旁证没误伤：/api/health 直连与经 nginx 都是 200

环境变量
    KB_APP          后端直连地址，默认 http://127.0.0.1:8081
    KB_GATEWAY      网关地址，默认 http://127.0.0.1（经 nginx:80）
    KB_INTERNAL_TOKEN  内部密钥，默认取 application-dev.yml 里那个公开的开发默认值
    KB_ADMIN_USER / KB_ADMIN_PASS  登录用账号，默认 admin / admin123456

依赖：只有本机 MySQL + 后端进程（+ 验网关那两条时要 nginx）。
需要登录接口可用，所以数据库必须是真的那个（H2 起不来 —— 没有种子用户）。
"""
import json
import os
import sys
import urllib.error
import urllib.request

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
GATEWAY_BASE = os.environ.get("KB_GATEWAY", "http://127.0.0.1").rstrip("/")
# 与 src/main/resources/application-dev.yml 的 kb.internal.token 保持一致
INTERNAL_TOKEN = os.environ.get(
    "KB_INTERNAL_TOKEN",
    "kb-platform-dev-only-internal-token-please-replace-0123456789",
)
ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("KB_ADMIN_PASS", "admin123456")

INGEST = "/internal/ai/callback/ingest"
RETRIEVAL_LOG = "/internal/ai/callback/retrieval-log"

# 【必须】本机注入了 HTTP_PROXY=http://127.0.0.1:10774，走代理打 127.0.0.1 会得到假 502。
# 空 ProxyHandler 显式关掉代理，不依赖调用方记得 unset。
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

RESULTS = []


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok), detail))
    print(("[PASS] " if ok else "[FAIL] ") + name + (("  -- " + detail) if detail else ""))


def call(base, path, method="GET", body=None, headers=None):
    """返回 (status, body_text)。非 2xx 不抛异常 —— 要断言的正是状态码本身。"""
    payload = None
    hdrs = dict(headers or {})
    if body is not None:
        payload = json.dumps(body).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(base + path, data=payload, method=method, headers=hdrs)
    try:
        with _OPENER.open(req, timeout=10) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def as_json(text):
    try:
        return json.loads(text)
    except Exception:
        return None


def main():
    print("== 后端直连 %s ==" % API_BASE)

    status, body = call(API_BASE, "/actuator/health")
    if status != 200:
        print("[FAIL] 后端没起来：GET /actuator/health -> %s %s" % (status, body[:200]))
        return 2
    print("[ok] /actuator/health -> 200")

    # ---- 1) 不带密钥 ----
    status, body = call(API_BASE, RETRIEVAL_LOG, "POST", {})
    payload = as_json(body) or {}
    check("直连：不带 X-Internal-Token 返回 401", status == 401, "实际 %s" % status)
    check("直连：业务码是 10002", payload.get("code") == 10002, "实际 %r" % payload.get("code"))
    check(
        "直连：文案是内部接口专用的那句（不是「登录已过期」）",
        payload.get("message") == "内部接口凭据缺失或无效",
        "实际 %r" % payload.get("message"),
    )
    check(
        "直连：响应体与 /api/** 同构（code/message/data/traceId 四个字段都在）",
        set(payload) >= {"code", "message", "data", "traceId"},
        "实际字段 %s" % sorted(payload),
    )
    check("直连：不是一个裸的 HTML 错误页", "<html" not in body.lower())

    # ---- 2) 密钥错 ----
    status, body = call(API_BASE, RETRIEVAL_LOG, "POST", {},
                        {"X-Internal-Token": "definitely-not-the-token-0123456789"})
    check("直连：密钥错误返回 401", status == 401, "实际 %s" % status)
    check("直连：密钥错误与「没带」的业务码一致（不给爆破者反馈）",
          (as_json(body) or {}).get("code") == 10002)

    # ---- 3) 合法 JWT 也不能过 ----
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

    # ---- 4) 密钥正确 → 穿过安全层 ----
    status, body = call(API_BASE, INGEST, "POST", {}, {"X-Internal-Token": INTERNAL_TOKEN})
    check("直连：密钥正确时不再是 401（当前应为 404，Controller 属 Step 2）",
          status != 401, "实际 %s" % status)
    if status == 404:
        check("直连：404 的业务码是 10004「接口不存在或尚未实现」（说明是过了闸门才没路由）",
              (as_json(body) or {}).get("code") == 10004,
              "实际 %r" % (as_json(body) or {}).get("code"))
    check("直连：GET 方法同样受闸门管（不是只挡 POST）",
          call(API_BASE, RETRIEVAL_LOG, "GET")[0] == 401)

    # ---- 5) 没误伤 /api/** ----
    check("直连：/api/health 匿名仍 200", call(API_BASE, "/api/health")[0] == 200)
    check("直连：/api/kb 匿名仍 401（走的是 JWT 那条线）",
          call(API_BASE, "/api/kb")[0] == 401)

    # ---- 6) 经 nginx ----
    print("== 网关 %s ==" % GATEWAY_BASE)
    status, body = call(GATEWAY_BASE, INGEST, "POST", {})
    check("经 nginx：/internal/** 返回 404（网关禁止外网暴露，文档 §1.1）",
          status == 404, "实际 %s" % status)
    check("经 nginx：404 来自 nginx 而不是后端（后端会给同构 JSON，这里不是）",
          "<html" in body.lower() or body.strip() == "", "实际 %r" % body[:120])
    status, body = call(GATEWAY_BASE, INGEST, "POST", {},
                        {"X-Internal-Token": INTERNAL_TOKEN})
    check("经 nginx：即使带上正确密钥也照挡 404（不给外部留后门）",
          status == 404, "实际 %s" % status)
    check("经 nginx：/api/health 仍 200（反代没被误伤）",
          call(GATEWAY_BASE, "/api/health")[0] == 200)

    passed = sum(1 for _, ok, _ in RESULTS if ok)
    total = len(RESULTS)
    print("\n===== %d/%d 通过 =====" % (passed, total))
    for name, ok, detail in RESULTS:
        if not ok:
            print("  FAIL %s  -- %s" % (name, detail))
    return 0 if passed == total else 1


if __name__ == "__main__":
    sys.exit(main())
