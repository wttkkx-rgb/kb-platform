#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真机验收：`POST /api/ai/chat`（§3.6.5 的 SSE 问答）整条链在真机上是什么行为。

为什么单开一个脚本，而不是并进 chat_api.py：
    chat_api.py 验的是「会话状态」与「检索调试」，两组都不碰 SSE。
    问答流是**三方**（浏览器 → Java → kb-ai）加两张表（chat_message / ai_retrieval_log）
    的联动，它需要 kb-ai 在线、需要对同一句问题做"直连 kb-ai vs 经 Java"的比对，
    塞进 chat_api.py 会让那个脚本同时依赖两个服务、失败时说不清是谁的问题。

它验证的五组事情

    A. 开流之前就该拒绝的（一个字节都不写）
       1. 未登录 → 401 + 10002
       2. question 为空 → 400 + 10001
       3. 会话不存在 → 404 + 10004
       4. 拿 lisi 的会话打 → 403 + 10003，且没往那个会话里写任何消息
    C. ★ Java 短路（请求里给一个不在可见集合里的 kbId）—— **不需要 kb-ai 在线**
       5. 200 + 事件流，事件序列是「start → retrieval → delta → done」**四帧、没有 stage**
          这个差别就是"没调 Python"的可见签名：Python 的拒答流一定有 stage 帧
       6. done.rejected=true / code=40003 / delta 文案逐字一致
       7. SSE 该有的三个响应头都在
       8. 库里 assistant 的 rejected=1
    B. 经 Java 的默认链路（不传 retrievalMode = §3.6.5 的 auto）—— 需要 kb-ai 在线
       9. ★ B-0（待定项 ⑮ 的判据，**与环境无关**）：直连 kb-ai、不传 retrievalMode、
          kbIds 传空数组（fail-closed，必然无召回）→ 必须是 200 + 拒答流。
          ⑮ 之前这里是 **503 embedding_not_configured**：那时"不传模式"写死落到 hybrid，
          而本机没有 embedding，于是 Java 的 auto 让整条问答在检索那一步就死掉。
      10. 经 Java 打同一句问题 → 200 + 事件流（不是 JSON）
      11. ★ 结局与落库口径自洽：流里说拒答 → 库里 rejected=1；流里说 error → rejected=0
          （把"失败"记成"拒答"会污染统计看板的拒答率，而这两者只差一个布尔）
      12. 检索日志一行，其 rejected 与流里的结局一致
      **这一组刻意不写"必须是拒答 / 必须是 40002"**：⑮ 定案后 auto 由 kb-ai 按能力挑，
      结局取决于本机有没有语料、有没有模型 —— 那是环境事实，不是契约。
    D. ★ 跨语言契约比对（需要 kb-ai 在线）
      13. 直连 kb-ai（kbIds 传空数组）拿它自己产的拒答流，与 C 组那条 Java 短路流比：
          事件名序列必须是它的子序列 / 同名事件的 JSON 键集合必须一致 /
          delta 正文与 done 的 code 必须一致。
          Java 侧那份"自己产出 SSE"的实现与 Python 的有分歧时，只有这一条能发现
    E. 「有召回」这个前提，以及各条路的 503 各自缺什么（需要 kb-ai 在线 + 可写的临时数据目录）
      14. 往 kb-ai ingest 一篇 md（kbId 指向本脚本建的库、deptId=1001）
      15. 直连 kb-ai 用 bm25 能召回它（**先把"有召回"这个前提证明出来**）
      16. ★ 直连 kb-ai（bm25、有召回）→ **按环境分支**：
          模型已配 → 200 + 真 `delta` + `citation`；没配 → 503 + `llm_not_configured`
      17. ★ 直连 kb-ai（**显式** hybrid）→ 503 + `embedding_not_configured`
          —— 这条与环境无关：embedding 是另一件事，配了模型也一样
      18. 没配模型时，两条 503 的 error 码不同 → "问答失败"不能只看状态码
      19. ★ 不传模式 + 有召回 → 同样按环境分支（关键是**失败原因与 embedding 无关**）：
          这一条从正面证明 auto 真的落到了 bm25、检索真的跑通了
      20. ★ **经 Java 的生成路径**（本脚本唯一覆盖"真的答出来"的地方）：同一句问题、
          同一个库 → 有模型时流里要有 `delta` 与 `citation`、库里 assistant 正文非空且
          `rejected=0`；没模型时是流内 `error(40002)`。两边的口径必须与直连一致

环境变量
    KB_APP          后端直连地址，默认 http://127.0.0.1:8081
    KB_AI_APP       kb-ai 地址，默认 http://127.0.0.1:8123（不在线则 B/D/E 组 SKIP）
    KB_AI_DATA_DIR  kb-ai 实际用的数据目录。**只用来判断"能不能往它库里写"** ——
                    kb-ai 没有删除接口，所以 E 组默认拒绝往非临时目录写（同 kb_ai_live.py）
    KB_ALLOW_DIRTY=1  显式表示"我知道 E 会写进那个库"
    KB_DB_*         见 lib/sqlcli.py

依赖：本机 MySQL + 后端进程。**会动数据库，但自建自清** —— 造 1 个知识库
（99400000001，INTERNAL 所以 zhangsan 天然可见）与 1 个 lisi 的会话（9940000000001），
通过 HTTP 建的会话是雪花号、记下来逐一删。id 段与 chat_api.py（992*）/ kb_stats.py（993*）
都不重叠，跑完自己核对"回到 0 行"。
"""
import json
import os
import shutil
import sys

# [gbk-guard] 控制台 GBK 下 decode('utf-8','replace') 可能产出 U+FFFD，print 会抛 UnicodeEncodeError 打断脚本；errors='replace' 让它变 ?，断言不受影响。
try:
    sys.stdout.reconfigure(errors="replace")
except Exception:  # noqa: BLE001
    pass
import tempfile
import time
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib.sqlcli import scalar, sql  # noqa: E402
# ★ 复用 kb_ai_live.py 的 SSE 读取器，**不在这里再抄一份**：两个脚本验的是同一条 SSE
#   契约的两端，各写一份解析器会让"Java 端宽容、Python 端严格"这类差异悄悄存在
#   （正是本项目 README 反复强调的"抄第二份会漂移"）。导入它还有一个我们想要的副作用：
#   它会把本机注入的 HTTP_PROXY 清掉。
from kb_ai_live import ai_headers, read_sse  # noqa: E402

API_BASE = os.environ.get("KB_APP", "http://127.0.0.1:8081").rstrip("/")
AI_BASE = os.environ.get("KB_AI_APP", "http://127.0.0.1:8123").rstrip("/")
AI_DATA_DIR = os.environ.get("KB_AI_DATA_DIR", "")
ALLOW_DIRTY = os.environ.get("KB_ALLOW_DIRTY") == "1"

PASSWORD = "admin123456"
USER_ZHANGSAN = 2
USER_LISI = 3

# ---- 靶子 ---------------------------------------------------------------
KB_ID = 99400000001             # INTERNAL → 全公司可读，zhangsan 无需授权就能看到
KB_CODE = "chat_stream_live"
TRACE = "chatstream-live"       # 本次所有请求都带它，清理检索日志时按它删
LISI_SESSION = 9940000000001    # lisi 的会话（用于 10003）
KB_NOT_VISIBLE = "999999999"    # 确定不在任何人的可见集合里 → 用它构造 Java 短路
SESSION_TITLE = "真机验证问答流"  # 本脚本建的会话的标题（便于在库里一眼认出来）

QUESTION = "年假有几天？"
RECALL_QUESTION = "年假有几天"
DOC_TEXT = "年假制度\n\n员工每年享有五天年假，工作满三年后增加到十天。\n"

_failed = []
_skipped = []
_passed = []
_created_sessions = []


def check(name, ok, detail=""):
    (_passed if ok else _failed).append(name)
    print("%s %s%s" % ("PASS" if ok else "FAIL", name, ("  | " + detail) if detail else ""))
    return ok


def skip(name, why):
    _skipped.append(name)
    print("SKIP %s  | %s" % (name, why))


def group(title):
    print("\n=== %s ===" % title)


# ------------------------------------------------------------------ HTTP

def _opener():
    # 本机注入了 HTTP_PROXY，走代理打 127.0.0.1 会得到假 502 —— 显式不带代理
    return urllib.request.build_opener(urllib.request.ProxyHandler({}))


def _request(url, method, payload, headers, timeout):
    req = urllib.request.Request(url, data=payload, method=method, headers=headers)
    try:
        with _opener().open(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", "replace"), \
                {k.lower(): v for k, v in resp.headers.items()}
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace"), {k.lower(): v for k, v in e.headers.items()}


def call(path, method="GET", body=None, token=None, headers=None, timeout=25):
    """打 Java。非 2xx 不抛异常 —— 要断言的就是状态码。"""
    hdrs = dict(headers or {})
    if token:
        hdrs["Authorization"] = "Bearer " + token
    payload = None
    if body is not None:
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    return _request(API_BASE + path, method, payload, hdrs, timeout)


def ai_json(path, body, timeout=25):
    """直连 kb-ai 打一个 JSON 接口（ingest / retrieve）。返回 (状态码, 解析后的对象或原文)。"""
    status, raw, _ = _request(AI_BASE + path, "POST",
                              json.dumps(body, ensure_ascii=False).encode("utf-8"),
                              ai_headers(AI_BASE + path, {"Content-Type": "application/json"}), timeout)
    try:
        return status, json.loads(raw)
    except Exception:  # noqa: BLE001
        return status, raw


def code_of(text):
    try:
        return json.loads(text).get("code")
    except Exception:  # noqa: BLE001
        return None


def login(username):
    status, raw, _ = call("/api/auth/login", "POST", {"username": username, "password": PASSWORD})
    if status != 200:
        return None
    try:
        return json.loads(raw)["data"]["token"]
    except Exception:  # noqa: BLE001
        return None


def chat(body, token, trace=TRACE):
    """打 /api/ai/chat 并把响应读成 SSE 帧 → (状态码, 响应头, [帧], 原始文本)。"""
    headers = {"X-Trace-Id": trace, "Accept": "text/event-stream"}
    if token:
        headers["Authorization"] = "Bearer " + token
    return read_sse(API_BASE + "/api/ai/chat", body, headers)


def frames_of(raw_frames):
    """read_sse 的帧 → [(事件名, payload 对象)]，data 解不出来给 None。"""
    out = []
    for frame in raw_frames:
        try:
            payload = json.loads("\n".join(frame.get("data") or []))
        except Exception:  # noqa: BLE001
            payload = None
        out.append((frame.get("event"), payload))
    return out


def events(parsed):
    return [name for name, _ in parsed]


def payload_of(parsed, event):
    for name, payload in parsed:
        if name == event:
            return payload
    return None


# ------------------------------------------------------------------ 环境探测

def kb_ai_online():
    try:
        status, _, _ = _request(AI_BASE + "/health", "GET", None, {}, 3)
        return status == 200
    except Exception:  # noqa: BLE001
        return False


def kb_ai_capabilities():
    """`/health` 里的能力现状。**E 组要靠它决定断言哪一支**。

    为什么要先问它、而不是直接断"应该 503"：模型配没配是**部署事实**，
    不是契约。同一份脚本在"接了模型"和"没接模型"两台机器上都该给出有意义的结论，
    而不是换一台就红。`/health` 暴露这两个字段就是为了这件事。
    """
    try:
        status, raw, _ = _request(AI_BASE + "/health", "GET", None, {}, 3)
        if status != 200:
            return {}
        return json.loads(raw)
    except Exception:  # noqa: BLE001
        return {}


def scratch_ok():
    """能不能往 kb-ai 的库里写。判据与 kb_ai_live.py 一致：目录名里带 live/scratch/temp。"""
    if not AI_DATA_DIR:
        return False
    name = os.path.basename(AI_DATA_DIR.rstrip("/\\")).lower()
    return ALLOW_DIRTY or any(word in name for word in ("live", "scratch", "temp"))


# ------------------------------------------------------------------ 夹具

def seed():
    sql("DELETE FROM kb_info WHERE id = %d;" % KB_ID)
    sql("INSERT INTO kb_info (id, name, code, description, visibility, chunk_size, chunk_overlap, owner_id) "
        "VALUES (%d, '%s', '%s', NULL, 'INTERNAL', 500, 75, %d);" % (KB_ID, SESSION_TITLE, KB_CODE, USER_ZHANGSAN))
    sql("DELETE FROM chat_session WHERE id = %d;" % LISI_SESSION)
    sql("INSERT INTO chat_session (id, user_id, title, kb_ids) "
        "VALUES (%d, %d, '%s（别人的）', NULL);" % (LISI_SESSION, USER_LISI, SESSION_TITLE))


def cleanup():
    statements = ["DELETE FROM kb_info WHERE id = %d;" % KB_ID,
                  "DELETE FROM chat_session WHERE id = %d;" % LISI_SESSION,
                  "DELETE FROM ai_retrieval_log WHERE trace_id LIKE '%s%%';" % TRACE]
    for session_id in _created_sessions:
        statements.append("DELETE FROM chat_message WHERE session_id = %d;" % session_id)
        statements.append("DELETE FROM chat_session WHERE id = %d;" % session_id)
    sql("".join(statements))


def leftovers():
    ids = ",".join(str(i) for i in _created_sessions) if _created_sessions else "0"
    return {
        "知识库": scalar("SELECT COUNT(*) FROM kb_info WHERE id = %d;" % KB_ID),
        "lisi 的会话": scalar("SELECT COUNT(*) FROM chat_session WHERE id = %d;" % LISI_SESSION),
        "本次建的会话": scalar("SELECT COUNT(*) FROM chat_session WHERE id IN (%s);" % ids),
        "本次的消息": scalar("SELECT COUNT(*) FROM chat_message WHERE session_id IN (%s);" % ids),
        "本次的检索日志": scalar("SELECT COUNT(*) FROM ai_retrieval_log WHERE trace_id LIKE '%s%%';" % TRACE),
        # ★ 兜底判据：上面那 5 条都只盯"记下来的 id"。第一次跑的时候就漏过一次 ——
        # 某条链路失败后没走到记录 sessionId 的那一步，于是它建的会话没人清。
        # 这里按"kb_ids 指向本脚本造的测试库"反查，能把那种漏网的行抓出来。
        "按 kb_ids 反查的残留会话": scalar(
            "SELECT COUNT(*) FROM chat_session WHERE kb_ids LIKE '%%%d%%' OR kb_ids LIKE '%%%s%%';"
            % (KB_ID, KB_NOT_VISIBLE)),
    }


# ------------------------------------------------------------------ 主流程

def main():
    ai_up = kb_ai_online()
    caps = kb_ai_capabilities() if ai_up else {}
    llm_up = bool((caps.get("llm") or {}).get("configured"))
    print("Java   = %s" % API_BASE)
    print("kb-ai  = %s%s" % (AI_BASE, "" if ai_up else "（不在线，B/D/E 组会 SKIP）"))
    if not ai_up:
        print("模型   = 未知（kb-ai 不在线）")
    elif llm_up:
        print("模型   = 已配置（E 组断言「能答出来」）")
    else:
        print("模型   = 未配置（E 组断言 503 llm_not_configured）")

    zhangsan = login("zhangsan")
    if not zhangsan:
        print("\n登录 zhangsan 失败（种子账号 %s）—— 先把后端与 MySQL 起起来。" % PASSWORD)
        print("这一层不 SKIP，因为后端就是被测对象。")
        return 2

    seed()
    try:
        run(zhangsan, ai_up, llm_up)
    finally:
        cleanup()
        group("F. 清理复核（自建自清）")
        for name, count in leftovers().items():
            check("跑完 %s 回到 0 行" % name, count == "0", "剩 %s 行" % count)

    print("\n=== 汇总 ===")
    print("通过 %d / 失败 %d / 跳过 %d" % (len(_passed), len(_failed), len(_skipped)))
    for name in _failed:
        print("  FAIL %s" % name)
    return 1 if _failed else 0


def run(zhangsan, ai_up, llm_up=False):
    # -------------------------------------------------------------- A
    group("A. 开流之前就该拒绝的（一个字节都不写）")
    status, _, _, raw = chat({"question": QUESTION}, None)
    check("未登录 → 401 + 10002", status == 401 and code_of(raw) == 10002,
          "HTTP=%s code=%s body=%s" % (status, code_of(raw), str(raw)[:120]))

    status, _, _, raw = chat({"question": "   "}, zhangsan)
    check("question 为空 → 400 + 10001", status == 400 and code_of(raw) == 10001,
          "HTTP=%s code=%s body=%s" % (status, code_of(raw), str(raw)[:160]))

    status, _, _, raw = chat({"sessionId": "989999", "question": QUESTION}, zhangsan)
    check("会话不存在 → 404 + 10004", status == 404 and code_of(raw) == 10004,
          "HTTP=%s code=%s body=%s" % (status, code_of(raw), str(raw)[:160]))

    status, _, _, raw = chat({"sessionId": str(LISI_SESSION), "question": QUESTION}, zhangsan)
    check("拿别人的会话打 → 403 + 10003", status == 403 and code_of(raw) == 10003,
          "HTTP=%s code=%s body=%s" % (status, code_of(raw), str(raw)[:160]))
    check("越权那一发没往别人的会话里写消息",
          scalar("SELECT COUNT(*) FROM chat_message WHERE session_id = %d;" % LISI_SESSION) == "0")

    # -------------------------------------------------------------- C
    group("C. ★ Java 短路（请求里给一个不在可见集合里的 kbId）")
    short_circuit = run_short_circuit(zhangsan)

    # -------------------------------------------------------------- B
    group("B. 经 Java 的默认链路（不传 retrievalMode = §3.6.5 的 auto）")
    if not ai_up:
        skip("整个 B 组", "kb-ai 不在线 —— 这条链路的结论由它决定")
    else:
        run_default_chain(zhangsan)

    # -------------------------------------------------------------- D
    group("D. ★ 跨语言契约比对：Java 短路流 vs kb-ai 自己产的拒答流")
    if not ai_up:
        skip("整个 D 组", "kb-ai 不在线，拿不到它的拒答流做对照")
    else:
        run_contract_compare(short_circuit)

    # -------------------------------------------------------------- E
    group("E. 「有召回」这个前提，以及两条 503 各自缺什么")
    if not ai_up:
        skip("整个 E 组", "kb-ai 不在线")
    elif not scratch_ok():
        skip("整个 E 组",
             "没能确认 kb-ai 用的是临时数据目录（KB_AI_DATA_DIR=%s）。E 组会往它库里写切片，"
             "而 kb-ai 没有删除接口，所以默认拒绝。要用它就把 kb-ai 起在临时目录上并把目录告诉本脚本，"
             "或显式 KB_ALLOW_DIRTY=1。" % (AI_DATA_DIR or "未提供"))
    else:
        run_recall_failure(zhangsan, llm_up)


def run_short_circuit(zhangsan):
    """可见范围为空 → Java 自己产出拒答流。**不需要 kb-ai 在线**。"""
    status, headers, frames, raw = chat({"question": QUESTION, "kbIds": [KB_NOT_VISIBLE]}, zhangsan)
    parsed = frames_of(frames)
    check("→ 200 + 事件流", status == 200 and bool(frames),
          "HTTP=%s frames=%d raw=%s" % (status, len(frames), raw[:120]))
    check("★ 只有四帧、且**没有 stage**（这是「没调 Python」的可见签名）",
          events(parsed) == ["start", "retrieval", "delta", "done"], "实际=%s" % events(parsed))
    done = payload_of(parsed, "done") or {}
    check("done.rejected=true 且 code=40003", done.get("rejected") is True and done.get("code") == 40003, str(done))
    check("delta 正文逐字是「未找到相关依据」",
          (payload_of(parsed, "delta") or {}).get("text") == "未找到相关依据",
          repr((payload_of(parsed, "delta") or {}).get("text")))
    check("响应头就是 SSE 该有的（text/event-stream + no-transform + X-Accel-Buffering: no）",
          "text/event-stream" in headers.get("content-type", "")
          and "no-transform" in headers.get("cache-control", "")
          and headers.get("x-accel-buffering") == "no",
          "content-type=%s cache-control=%s x-accel-buffering=%s"
          % (headers.get("content-type"), headers.get("cache-control"), headers.get("x-accel-buffering")))

    session_id = (payload_of(parsed, "start") or {}).get("sessionId")
    if session_id:
        _created_sessions.append(int(session_id))
    check("库里 assistant 的 rejected=1",
          session_id is not None and scalar(
              "SELECT rejected FROM chat_message WHERE session_id = %s AND role = 'assistant';"
              % session_id) == "1", "sessionId=%s" % session_id)

    # ---- 会话的两个时间戳与检索日志（这一组总能拿到 sessionId，所以放在这里验）----
    assistant_id = scalar("SELECT id FROM chat_message WHERE session_id = %s AND role = 'assistant';" % session_id) \
        if session_id else None
    check("★ 流里的 messageId 就是 assistant 那一行的 id（待定项 ⑭ 的落点）",
          assistant_id is not None
          and str(assistant_id) == str((payload_of(parsed, "done") or {}).get("messageId"))
          == str((payload_of(parsed, "start") or {}).get("messageId")),
          "库里=%s 流里 done=%s start=%s" % (assistant_id, (payload_of(parsed, "done") or {}).get("messageId"),
                                           (payload_of(parsed, "start") or {}).get("messageId")))
    check("会话的 last_message_at 被推到了非 NULL（会话列表的排序字段）",
          session_id is not None and (scalar(
              "SELECT IFNULL(last_message_at,'NULL') FROM chat_session WHERE id = %s;" % session_id)
              or "NULL") != "NULL")
    # ★ 按 session_id 收窄：本脚本的所有请求共用同一个 traceId，只按 trace 查会取到别的组的行
    #   （第一版就是这么错的 —— scalar 只回第一行，拿到的是 C 组那条 rejected=1 的日志）
    check("检索日志的 sessionId / messageId 都对得上",
          session_id is not None and scalar(
              "SELECT CONCAT(IFNULL(session_id,'NULL'), '|', IFNULL(message_id,'NULL')) "
              "FROM ai_retrieval_log WHERE session_id = %s;" % session_id)
          == "%s|%s" % (session_id, assistant_id),
          "实际=%s 期望=%s|%s" % (scalar("SELECT CONCAT(IFNULL(session_id,'NULL'), '|', IFNULL(message_id,'NULL')) "
                                     "FROM ai_retrieval_log WHERE session_id = %s;" % session_id),
                                session_id, assistant_id))

    if session_id:
        # ★ H2 验不了的那一条：再问一轮，updated_at 必须往前走。
        #   **放在最后**：前面那几条"检索日志只有一行"的断言依赖"这一会话此刻只有一轮"
        before = scalar("SELECT updated_at FROM chat_session WHERE id = %s;" % session_id)
        chat({"sessionId": str(session_id), "question": QUESTION, "kbIds": [KB_NOT_VISIBLE]}, zhangsan)
        after = scalar("SELECT updated_at FROM chat_session WHERE id = %s;" % session_id)
        check("★ 再问一轮后 chat_session.updated_at 往前走了（MySQL 的 ON UPDATE，H2 验不了）",
              before is not None and after is not None and after > before, "before=%s after=%s" % (before, after))
    return parsed


def create_session(token, kb_ids):
    """先用 §3.6.1 的接口把会话建出来，这样 id 一定拿得到、也一定记得清。

    为什么不靠"不传 sessionId 让后端新建"：那样 id 只在成功流的 {@code start} 帧里出现，
    某条链路一旦在开流前失败（比如出站 503），脚本就**拿不到 id、也就清不掉它** ——
    第一次跑真机时正是这么在真库里留下 4 个会话 8 条消息的（已手工清掉）。
    """
    body = {"title": SESSION_TITLE}
    if kb_ids:
        body["kbIds"] = kb_ids
    status, raw, _ = call("/api/chat/sessions", "POST", body, token, {"X-Trace-Id": TRACE})
    session_id = None
    if status == 200:
        try:
            session_id = json.loads(raw)["data"]["sessionId"]
        except Exception:  # noqa: BLE001
            session_id = None
    if session_id:
        _created_sessions.append(int(session_id))
    return session_id


def run_default_chain(zhangsan):
    """`retrievalMode` 不传（= §3.6.5 的 auto）时，经 Java 的真实结局。

    ★ 待定项 ⑮ 定案（方案 B）之后，这一组**不再断言"它必须失败"**。
      auto 由 kb-ai 按自己的能力挑模式（没 embedding 走 bm25、有了走 hybrid），
      所以最后的结局取决于两件环境事实：本机有没有语料（能不能召回）、有没有模型
      （能不能答）。把它们写成断言，等于让脚本在"换台机器"时无意义地变红。

      这里断言的是**结局与落库口径自洽** —— 这才是 Java 那一层的责任：
      流里说拒答，库里就必须 rejected=1；流里说 error，库里就必须 rejected=0
      （把失败记成拒答会直接污染统计看板的拒答率，而两者只差一个布尔）。

      而"⑮ 真的生效了"由 B-0 单独钉住，那条**与环境无关**。
    """
    # ---- B-0：⑮ 的判据。kbIds 传空数组 → kb-ai fail-closed，必然 0 候选 ----
    # 不依赖库里有没有语料、不依赖 zhangsan 的部门集合，所以任何环境都该是这个结果。
    status, _, frames, raw = read_sse(AI_BASE + "/ai/chat", {
        "question": QUESTION, "deptIds": ["1001"], "kbIds": [],
    })
    parsed = frames_of(frames)
    check("★ B-0 不传模式 + 必然无召回 → 200 + 拒答流（⑮ 之前这里固定是 503 embedding）",
          status == 200 and (payload_of(parsed, "done") or {}).get("code") == 40003,
          "HTTP=%s 事件=%s raw=%s" % (status, events(parsed), str(raw)[:140]))

    # ---- B-1：经 Java 打一轮 ----
    session_id = create_session(zhangsan, [str(KB_ID)])
    if not check("先建一个会话（用 §3.6.1 的接口，好在跑完能确定地删掉）", session_id is not None):
        return

    status, headers, frames, raw = chat({"sessionId": str(session_id), "question": QUESTION}, zhangsan)
    parsed = frames_of(frames)
    check("经 Java 的 auto → 200 + 事件流", status == 200 and bool(frames),
          "HTTP=%s 事件=%s raw=%s" % (status, events(parsed), str(raw)[:140]))
    check("失败也在流里表达（Content-Type 仍是事件流，不是 JSON）",
          "text/event-stream" in headers.get("content-type", ""),
          "content-type=%s" % headers.get("content-type"))

    done = payload_of(parsed, "done") or {}
    error = payload_of(parsed, "error") or {}
    if done:
        outcome = "reject" if done.get("rejected") else "answer"
    elif error:
        outcome = "error(%s)" % error.get("code")
    else:
        outcome = "unknown"
    # 这条打印是给人看的：同一句问题在不同机器上会走到不同结局，得能一眼看出来为什么
    print("     结局=%s  事件=%s  文案=%r" % (
        outcome, events(parsed), (payload_of(parsed, "delta") or {}).get("text") or error.get("message")))
    check("得到了一个明确结局（拒答 / 回答 / 流内 error），而不是一条没有终点的流",
          outcome != "unknown", "事件=%s" % events(parsed))

    # ---- B-2：结局 ↔ 落库，两边口径必须一致 ----
    assistant = scalar("SELECT CONCAT(IFNULL(content,'NULL'), '|', rejected) FROM chat_message "
                       "WHERE session_id = %s AND role = 'assistant';" % session_id)
    check("user 消息也落了（这一轮在历史里看得见）",
          scalar("SELECT content FROM chat_message WHERE session_id = %s AND role = 'user';"
                 % session_id) == QUESTION)
    if outcome in ("reject", "answer"):
        check("★ 流里是拒答/回答 → 库里 rejected=%s 且正文非空" % ("1" if outcome == "reject" else "0"),
              assistant is not None and assistant.endswith("|" + ("1" if outcome == "reject" else "0"))
              and not assistant.startswith("NULL|"),
              "实际=%s" % assistant)
        if outcome == "reject":
            check("拒答的正文就是流里那句 delta（两边逐字一致）",
                  assistant is not None and assistant.startswith(
                      (payload_of(parsed, "delta") or {}).get("text", "\0")),
                  "实际=%s" % assistant)
    else:
        check("★ 流里是 error → 库里 rejected=0（**失败不是拒答**，记错会污染拒答率）",
              assistant is not None and assistant.endswith("|0") and not assistant.startswith("NULL|"),
              "实际=%s" % assistant)

    # ---- B-3：检索日志与流里的结局同口径 ----
    log_row = scalar("SELECT CONCAT(hit, '|', rejected) FROM ai_retrieval_log "
                     "WHERE trace_id = '%s' AND session_id = %s;" % (TRACE, session_id))
    expected_rejected = "1" if outcome == "reject" else "0"
    check("检索日志一行，其 rejected 与流里的结局一致（拒答才算拒答）",
          log_row is not None and log_row.endswith("|" + expected_rejected),
          "实际=%s 期望以 |%s 结尾" % (log_row, expected_rejected))


def run_contract_compare(short_circuit):
    """Java 自己产的拒答流 vs kb-ai 产的拒答流 —— 两份实现不许各自漂移。"""
    status, _, frames, raw = read_sse(AI_BASE + "/ai/chat",
                                      {"question": QUESTION, "deptIds": ["1001"], "kbIds": [],
                                       "retrievalMode": "bm25"})
    if status != 200 or not frames:
        check("直连 kb-ai（空 kbIds）拿到它自己的拒答流", False, "HTTP=%s raw=%s" % (status, str(raw)[:160]))
        return
    ai_frames = frames_of(frames)
    check("直连 kb-ai（空 kbIds）拿到它自己的拒答流", True, "事件=%s" % events(ai_frames))

    java_events = events(short_circuit)
    ai_events = events(ai_frames)
    cursor = iter(ai_events)
    is_subsequence = all(any(item == event for item in cursor) for event in java_events)
    check("★ Java 短路流的事件序列是 kb-ai 拒答流的子序列（少发的只能是过程提示 stage）",
          is_subsequence, "Java=%s kb-ai=%s" % (java_events, ai_events))

    mismatched = []
    for name in sorted(set(java_events)):
        java_keys = sorted((payload_of(short_circuit, name) or {}).keys())
        ai_keys = sorted((payload_of(ai_frames, name) or {}).keys())
        if java_keys != ai_keys:
            mismatched.append("%s: Java=%s kb-ai=%s" % (name, java_keys, ai_keys))
    check("★ 同名事件的 JSON 键集合一致（两份实现不许各自加字段）",
          not mismatched, "；".join(mismatched) or "全部一致")

    java_delta = (payload_of(short_circuit, "delta") or {}).get("text")
    ai_delta = (payload_of(ai_frames, "delta") or {}).get("text")
    check("拒答文案两边逐字一致", java_delta == ai_delta == "未找到相关依据",
          "Java=%r kb-ai=%r" % (java_delta, ai_delta))

    java_done = payload_of(short_circuit, "done") or {}
    ai_done = payload_of(ai_frames, "done") or {}
    check("done 的 rejected 与 code 两边一致",
          java_done.get("rejected") == ai_done.get("rejected") and java_done.get("code") == ai_done.get("code"),
          "Java=%s kb-ai=%s" % (java_done, ai_done))


def run_recall_failure(zhangsan, llm_up):
    """证明「有召回」这个前提成立，并按**当前能力**断言每条路该有的结果。

    ★ 这一组刻意分两支：模型配没配是**部署事实**，不是契约。
      同一份脚本要在"接了模型"和"没接模型"两台机器上都给出有意义的结论 ——
      把环境事实写成断言，换台机器就会无意义地变红（B 组上一版就吃过这个亏）。
    """
    workspace = tempfile.mkdtemp(prefix="chatstream-live-")
    try:
        md = os.path.join(workspace, "年假制度.md")
        with open(md, "w", encoding="utf-8") as fh:
            fh.write(DOC_TEXT)

        status, body = ai_json("/ai/ingest", {
            "docId": "994000000099", "kbId": str(KB_ID), "docTitle": "年假制度", "deptId": "1001",
            "aclDeptIds": ["1001"], "fileUrl": "file:///" + md.replace("\\", "/"),
            "fileType": "md", "chunkSize": 200, "chunkOverlap": 20, "indexVersion": 1,
            "callbackUrl": "/internal/ai/callback/ingest",
        })
        if not check("往 kb-ai ingest 一篇 md（kbId 指向本脚本建的库、deptId=1001）",
                     status == 200, "HTTP=%s body=%s" % (status, str(body)[:160])):
            return
        time.sleep(1.0)  # ingest 是异步的，等它落库

        status, body = ai_json("/ai/retrieve", {
            "question": RECALL_QUESTION, "deptIds": ["1001"], "kbIds": [str(KB_ID)],
            "topK": 5, "retrievalMode": "bm25",
        })
        segments = (body or {}).get("segments") if isinstance(body, dict) else None
        check("直连 kb-ai 用 bm25 能召回刚 ingest 的切片（先把「有召回」这个前提证明出来）",
              status == 200 and bool(segments), "HTTP=%s segments=%s" % (status, len(segments or [])))

        # ① bm25 + 有召回：模型在就真答，不在就报缺模型
        status_bm25, _, frames_bm25, raw_bm25 = read_sse(AI_BASE + "/ai/chat", {
            "question": RECALL_QUESTION, "deptIds": ["1001"], "kbIds": [str(KB_ID)],
            "retrievalMode": "bm25",
        })
        parsed_bm25 = frames_of(frames_bm25)
        if llm_up:
            check("★ 直连 kb-ai（bm25、有召回、模型已配）→ 200 + 真 delta + citation",
                  status_bm25 == 200
                  and "delta" in events(parsed_bm25) and "citation" in events(parsed_bm25),
                  "HTTP=%s 事件=%s" % (status_bm25, events(parsed_bm25)))
        else:
            check("★ 直连 kb-ai（bm25、有召回）→ 503 + llm_not_configured（缺的确实是模型）",
                  status_bm25 == 503 and "llm_not_configured" in str(raw_bm25),
                  "HTTP=%s raw=%s" % (status_bm25, str(raw_bm25)[:140]))

        # ② **显式**要 hybrid → 缺的是 embedding。这条与环境无关：
        #   ★ 必须显式传 —— ⑮ 定案后"不传模式"已经不等于 hybrid 了（见下一条）。
        status_hybrid, _, _, raw_hybrid = read_sse(AI_BASE + "/ai/chat", {
            "question": RECALL_QUESTION, "deptIds": ["1001"], "kbIds": [str(KB_ID)],
            "retrievalMode": "hybrid",
        })
        check("★ 直连 kb-ai（**显式** hybrid）→ 503 + embedding_not_configured（与配没配模型无关）",
              status_hybrid == 503 and "embedding_not_configured" in str(raw_hybrid),
              "HTTP=%s raw=%s" % (status_hybrid, str(raw_hybrid)[:140]))

        if not llm_up:
            check("★ 两条 503 的原因不同（缺模型 vs 缺 embedding）—— 「问答失败」不能只看状态码",
                  "llm_not_configured" in str(raw_bm25) and "embedding_not_configured" in str(raw_hybrid))

        # ③ 不传模式 + 有召回：证明 auto 落到 bm25 且检索跑通了（失败原因必须与 embedding 无关）
        status_auto, _, frames_auto, raw_auto = read_sse(AI_BASE + "/ai/chat", {
            "question": RECALL_QUESTION, "deptIds": ["1001"], "kbIds": [str(KB_ID)],
        })
        parsed_auto = frames_of(frames_auto)
        if llm_up:
            check("★ 不传模式 + 有召回 → 200 + 真 delta（auto 落到 bm25 且检索跑通了）",
                  status_auto == 200 and "delta" in events(parsed_auto),
                  "HTTP=%s 事件=%s" % (status_auto, events(parsed_auto)))
        else:
            check("★ 不传模式 + 有召回 → llm_not_configured（**不是** embedding 的错）",
                  status_auto == 503 and "llm_not_configured" in str(raw_auto),
                  "HTTP=%s raw=%s" % (status_auto, str(raw_auto)[:140]))

        run_generate_through_java(zhangsan, llm_up)
    finally:
        shutil.rmtree(workspace, ignore_errors=True)


def run_generate_through_java(zhangsan, llm_up):
    """★ 经 Java 的**生成**路径 —— 本脚本唯一覆盖"真的答出来"的地方。

    为什么放在 E 组而不是 B 组：这里是**刚证明完"有召回"**的位置。
    B 组跑在 ingest 之前，那时 kb-ai 库里对这个范围一条切片都没有，只能走到拒答。

    断言的是"两边口径一致"：直连 kb-ai 能答，经 Java 也必须能答；
    直连 503，经 Java 就必须是流内 `error(40002)`。**不一致就说明透传或落库有问题**。
    """
    session_id = create_session(zhangsan, [str(KB_ID)])
    if not check("E-20 先建一个会话（跑完能确定地删掉）", session_id is not None):
        return

    status, headers, frames, raw = chat(
        {"sessionId": str(session_id), "question": RECALL_QUESTION, "kbIds": [str(KB_ID)]}, zhangsan
    )
    parsed = frames_of(frames)
    kinds = events(parsed)

    if llm_up:
        check("★ E-20 经 Java 的生成路径 → 200 + delta + citation + done(rejected=false)",
              status == 200 and "delta" in kinds and "citation" in kinds
              and (payload_of(parsed, "done") or {}).get("rejected") is False,
              "HTTP=%s 事件=%s" % (status, kinds))
        answer = scalar("SELECT CONCAT(IFNULL(content,'NULL'), '|', rejected, '|', IFNULL(latency_ms,'NULL')) "
                        "FROM chat_message WHERE session_id = %s AND role = 'assistant';" % session_id)
        check("★ 库里 assistant 的正文非空、rejected=0、latency_ms 有值（不是占位行）",
              answer is not None and not answer.startswith("NULL|") and "|0|" in answer
              and not answer.endswith("|NULL"),
              "实际=%s" % answer)
    else:
        check("★ E-20 没有模型时经 Java → 流内 error(40002)（与直连的 503 同源）",
              status == 200 and kinds == ["error"]
              and (payload_of(parsed, "error") or {}).get("code") == 40002,
              "HTTP=%s 事件=%s" % (status, kinds))

    # 检索记录的 hit 口径与上面那个分支连在一起，**要分开断言不要说成一件事**：
    #   - 答成了：Java 从流里读到了 `retrieval` 事件 → hit=1；
    #   - 没有模型（开流前就 503）：Java 一帧都没收到，**它不知道有没有召回** → 记 0。
    # 后者是已知缺口（统计看板会把这种"没答成"的轮次算成未命中），不是本次要修的东西；
    # 这里把它**如实钉住**，免得日后有人以为 hit 恒等于"检索有没有命中"。
    hit = scalar("SELECT hit FROM ai_retrieval_log WHERE trace_id = '%s' AND session_id = %s;"
                 % (TRACE, session_id))
    if llm_up:
        check("★ 这一轮的检索日志 hit=1（有召回的问答必须进统计）", hit == "1", "实际=%s" % hit)
    else:
        check("开流前就失败时 hit 记 0（Java 拿不到 retrieval 事件，已知缺口）",
              hit == "0", "实际=%s" % hit)


if __name__ == "__main__":
    sys.exit(main())
