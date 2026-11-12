# -*- coding: utf-8 -*-
"""kb-ai 索引对账 —— MySQL 里已经删掉的库 / 文档，`chunk` 表里还留着多少。

## 为什么需要这个脚本

删文档、删库都会在事务提交后调 kb-ai 的 `POST /ai/purge`（§4.6）。但那条链路
**失败只记 ERROR、不会重试**：删库时文档还在 PENDING、kb-ai 刚好重启、网络抖一下，
切片就留在 `kb.sqlite3` 里了。

后果不是"还能搜到已删文档"（检索的候选集是 `kb_id IN (可见库)`，被删的库天然
进不去），而是：

- 磁盘上白白占着向量；
- `/health` 的 `store.kbs / docs / chunks` 与 MySQL 对不上，排查时误导人；
- 将来做"按库统计 / 清理"时口径是错的。

## 真源是 MySQL，不是 kb-ai

活库 = `kb_info.deleted = 0`，活文档 = `kb_doc.deleted = 0`。
kb-ai 的 `chunk` 表只用来回答"实际存了哪些 kb_id / doc_id"。

## 跑法

    # 1) 只报告，不删任何东西（默认）
    python tools/verify/reconcile_index.py

    # 2) 确认后清理（调 /ai/purge，幂等；需要内部 token）
    set KB_AI_INTERNAL_TOKEN=...
    python tools/verify/reconcile_index.py --apply

    # 换环境
    KB_AI_BASE=http://127.0.0.1:8000 KB_AI_DB=... python tools/verify/reconcile_index.py

## 退出码

- `0`：一致（或 `--apply` 后已清干净）
- `1`：发现孤儿（dry-run 时）或清理后仍不一致
- `2`：环境 / 查询失败（MySQL 连不上、sqlite 不存在、没给 token）

## 安全边界

- **默认绝不写**：不带 `--apply` 时只读 sqlite + 只发 GET。
- 只按"MySQL 里已经不存在的 kb / doc"删；活库活文档永远不进 purge 请求。
- 整库孤儿用 `{kbId}` 清，库内存量孤儿用 `{kbId, docIds}` 清，两种粒度都幂等。
- 不直接写 kb-ai 的 sqlite：清理统一走 `/ai/purge`，避免绕过它的分词缓存失效逻辑。
"""
from __future__ import annotations

import json
import os
import sqlite3
import sys

# [gbk-guard] 控制台 GBK 下 decode('utf-8','replace') 可能产出 U+FFFD，print 会抛 UnicodeEncodeError 打断脚本；errors='replace' 让它变 ?，断言不受影响。
try:
    sys.stdout.reconfigure(errors="replace")
except Exception:  # noqa: BLE001
    pass
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lib.sqlcli import sql, sql_ready  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
BASE = os.environ.get("KB_AI_BASE", "http://127.0.0.1:8000").rstrip("/")
SQLITE = Path(os.environ.get("KB_AI_DB", str(ROOT / "kb-ai" / "data" / "kb.sqlite3")))
TOKEN = os.environ.get("KB_AI_INTERNAL_TOKEN", "")

# 本机开发默认值，和 `启动kb-ai.cmd` 里那组保持一致；生产必须注入环境变量。
DEV_TOKEN = "kb-platform-dev-only-internal-token-please-replace-0123456789"

_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class EnvError(RuntimeError):
    """环境不满足，对应退出码 2 —— 与"发现孤儿"区分开。"""


# ----------------------------------------------------------------------
# 读两端
# ----------------------------------------------------------------------

def mysql_rows(statement: str) -> list[list[str]]:
    if not sql_ready():
        raise EnvError("连不上 MySQL（KB_MYSQL / KB_DB_USER / KB_DB_PASS？）")
    lines = sql(statement)
    if lines is None:
        raise EnvError("SQL 执行失败：%s" % statement[:80])
    return [line.split("\t") for line in lines]


def load_mysql() -> dict:
    kbs = {}
    for row in mysql_rows("SELECT id, code, name, deleted FROM kb_info;"):
        kbs[row[0]] = {"code": row[1], "name": row[2], "deleted": row[3] == "1"}
    docs = {}
    for row in mysql_rows("SELECT id, kb_id, title, status, deleted FROM kb_doc;"):
        docs[row[0]] = {
            "kbId": row[1],
            "title": row[2],
            "status": row[3],
            "deleted": row[4] == "1",
        }
    return {"kbs": kbs, "docs": docs}


def load_chunks() -> list[tuple[str, str, int]]:
    if not SQLITE.exists():
        raise EnvError("kb-ai 的 sqlite 不存在：%s（KB_AI_DB 指错了？）" % SQLITE)
    con = sqlite3.connect("file:%s?mode=ro" % SQLITE.as_posix(), uri=True)
    try:
        return [
            (str(kb), str(doc), int(n))
            for kb, doc, n in con.execute(
                "SELECT kb_id, doc_id, COUNT(*) FROM chunk GROUP BY kb_id, doc_id"
            )
        ]
    except sqlite3.Error as exc:
        raise EnvError("读 chunk 表失败：%s" % exc) from exc
    finally:
        con.close()


def health() -> dict | None:
    try:
        with _OPENER.open(BASE + "/health", timeout=5) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except (urllib.error.URLError, ValueError, OSError):
        return None


# ----------------------------------------------------------------------
# 分类
# ----------------------------------------------------------------------

def classify(mysql: dict, chunks: list[tuple[str, str, int]]) -> dict:
    alive_kbs = {k for k, v in mysql["kbs"].items() if not v["deleted"]}
    alive_docs = {k: v["kbId"] for k, v in mysql["docs"].items() if not v["deleted"]}

    orphan_kb: dict[str, dict] = {}
    orphan_doc: dict[str, dict] = {}
    indexed: set[tuple[str, str]] = set()

    for kb_id, doc_id, count in chunks:
        indexed.add((kb_id, doc_id))
        if kb_id not in alive_kbs:
            bucket = orphan_kb.setdefault(kb_id, {"chunks": 0, "docs": set()})
            bucket["chunks"] += count
            bucket["docs"].add(doc_id)
        elif doc_id not in alive_docs or alive_docs[doc_id] != kb_id:
            # 文档已逻辑删除，或文档行挂在另一个库上（正常不会发生，发生了按孤儿处理）
            orphan_doc.setdefault(kb_id, {})[doc_id] = \
                orphan_doc.get(kb_id, {}).get(doc_id, 0) + count

    missing = [
        (doc_id, meta["kbId"], meta["title"])
        for doc_id, meta in mysql["docs"].items()
        if not meta["deleted"]
        and (meta["kbId"], doc_id) not in indexed
    ]

    return {
        "aliveKbs": alive_kbs,
        "aliveDocs": alive_docs,
        "orphanKb": orphan_kb,
        "orphanDoc": orphan_doc,
        "missing": missing,
    }


def describe_kb(mysql: dict, kb_id: str) -> str:
    meta = mysql["kbs"].get(kb_id)
    if not meta:
        return "kb_info 里也没有这一行"
    state = "已逻辑删除" if meta["deleted"] else "活库"
    return "%s（%s，%s）" % (meta["name"], meta["code"], state)


def describe_doc(mysql: dict, doc_id: str) -> str:
    meta = mysql["docs"].get(doc_id)
    if not meta:
        return "文档行已不存在"
    state = "已逻辑删除" if meta["deleted"] else "活文档（挂在库 %s）" % meta["kbId"]
    return "《%s》%s，%s" % (meta["title"], doc_id, state)


def report(mysql: dict, state: dict, chunks_total: int) -> bool:
    """打印分类结果，返回是否干净（没有孤儿）。"""
    orphan_kb = state["orphanKb"]
    orphan_doc = state["orphanDoc"]
    clean = not orphan_kb and not orphan_doc

    print("MySQL：活库 %d / 活文档 %d；kb-ai：切片 %d 条"
          % (len(state["aliveKbs"]), len(state["aliveDocs"]), chunks_total))
    h = health()
    if h and "store" in h:
        print("kb-ai /health：kbs=%s docs=%s chunks=%s"
              % (h["store"].get("kbs"), h["store"].get("docs"), h["store"].get("chunks")))

    if orphan_kb:
        print("\n[ORPHAN] 整库孤儿（库已删，切片还在）：")
        for kb_id, bucket in sorted(orphan_kb.items()):
            print("  - %s：%d 条切片 / %d 篇文档，%s"
                  % (kb_id, bucket["chunks"], len(bucket["docs"]), describe_kb(mysql, kb_id)))
    if orphan_doc:
        print("\n[ORPHAN] 文档孤儿（库还在，文档已删）：")
        for kb_id, docs in sorted(orphan_doc.items()):
            print("  - 库 %s（%s）：%d 篇"
                  % (kb_id, describe_kb(mysql, kb_id), len(docs)))
            for doc_id, count in sorted(docs.items()):
                print("      · %d 条切片 ← %s" % (count, describe_doc(mysql, doc_id)))
    if clean:
        print("\n[OK] 一致：chunk 表里没有已删库 / 已删文档的残留。")

    if state["missing"]:
        print("\n[WARN] 活文档没有切片（可能还在解析，也可能是空文档；不自动处理）：")
        for doc_id, kb_id, title in state["missing"][:20]:
            print("  - 《%s》%s 库 %s" % (title, doc_id, kb_id))
        if len(state["missing"]) > 20:
            print("  … 共 %d 篇" % len(state["missing"]))
    return clean


# ----------------------------------------------------------------------
# 清理
# ----------------------------------------------------------------------

def post_purge(body: dict) -> dict:
    data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        BASE + "/ai/purge", data=data, method="POST",
        headers={"Content-Type": "application/json", "X-Internal-Token": TOKEN},
    )
    with _OPENER.open(req, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def apply(mysql: dict, state: dict) -> int:
    if not TOKEN:
        raise EnvError("--apply 需要 KB_AI_INTERNAL_TOKEN（与 Java 的 kb.internal.token 一致）")
    if not state["orphanKb"] and not state["orphanDoc"]:
        print("\n没有需要清理的东西。")
        return 0

    failed = 0
    for kb_id in sorted(state["orphanKb"]):
        try:
            resp = post_purge({"kbId": kb_id})
            print("  [OK] 清整库 %s：matchedDocs=%s deletedChunks=%s"
                  % (kb_id, resp.get("matchedDocs"), resp.get("deletedChunks")))
        except (urllib.error.URLError, urllib.error.HTTPError, ValueError, OSError) as exc:
            failed += 1
            print("  [FAIL] 清整库 %s 失败：%s" % (kb_id, exc))

    for kb_id, docs in sorted(state["orphanDoc"].items()):
        if kb_id in state["orphanKb"]:
            continue  # 整库已经清过，别重复发
        doc_ids = sorted(docs)
        try:
            resp = post_purge({"kbId": kb_id, "docIds": doc_ids})
            print("  [OK] 清库 %s 的 %d 篇孤儿文档：matchedDocs=%s deletedChunks=%s"
                  % (kb_id, len(doc_ids), resp.get("matchedDocs"), resp.get("deletedChunks")))
        except (urllib.error.URLError, urllib.error.HTTPError, ValueError, OSError) as exc:
            failed += 1
            print("  [FAIL] 清库 %s 的孤儿文档失败：%s" % (kb_id, exc))

    return failed


# ----------------------------------------------------------------------
# main
# ----------------------------------------------------------------------

def main() -> int:
    args = sys.argv[1:]
    if "--help" in args or "-h" in args:
        print(__doc__)
        return 0
    do_apply = "--apply" in args
    unknown = [a for a in args if a != "--apply"]
    if unknown:
        print("未知参数：%s（只支持 --apply）" % " ".join(unknown))
        return 2

    if not TOKEN:
        # dry-run 不需要 token；apply 才要。这里只提示，不报错。
        print("提示：未设置 KB_AI_INTERNAL_TOKEN，只能做只读对账（--apply 会拒绝）。")

    try:
        mysql = load_mysql()
        chunks = load_chunks()
        total = sum(n for _, _, n in chunks)
        state = classify(mysql, chunks)
        clean = report(mysql, state, total)

        if not do_apply:
            if not clean:
                print("\n修复：确认上面列出的都是该删的，再加 --apply（调 /ai/purge，幂等）。")
            return 0 if clean else 1

        print("\n开始清理（/ai/purge）…")
        failed = apply(mysql, state)
        if failed:
            print("\n[FAIL] %d 次清理失败，看 kb-ai 日志后重跑本脚本（幂等）。" % failed)
            return 1

        # 清完再读一次，用同一套分类证明真的干净了
        after_chunks = load_chunks()
        after = classify(mysql, after_chunks)
        print("\n清理后复查：")
        clean_after = report(mysql, after, sum(n for _, _, n in after_chunks))
        return 0 if clean_after else 1
    except EnvError as exc:
        print("[FAIL] %s" % exc)
        return 2


if __name__ == "__main__":
    sys.exit(main())