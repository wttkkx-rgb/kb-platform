"""切片库（sqlite）。

【为什么是 sqlite，不是 Chroma / Qdrant / Milvus】
本轮（2026-10-16 拍板）连 embedding 都还没接，谈向量库为时过早；而**切片元数据与正文
现在就必须有地方放** —— 不然 ingest 打通了也没东西可查。sqlite 是标准库自带、
零部署、单文件，正好够用，而且它能把"权限过滤"这件事讲清楚（一条 WHERE，可读可验）。

接向量检索时，向量**另外**存（numpy 文件或向量库），切片元数据继续留在这里：
两者用 `segment_id` 关联。这样换向量库不用迁数据。

【为什么正文存在这里，而不是像 §3.5.11 说的"正文在向量库"】
§3.5.11 那句话的落点是**Java 侧**（`kb_doc_segment` 不存正文），说的是"Java 不持有正文"。
kb-ai 是向量库的宿主，正文当然在它这儿。等接了真向量库，正文是否随向量一起搬过去，
是那一轮的事；对 Java 而言的契约（`/api/doc/{id}/segments/{sid}` 能取到原文）不变。

【为什么不用 JSON 列存 acl_dept_ids 再查它】
`acl_dept_ids` 要写进元数据（§4.1 的硬要求），但过滤**不用它** ——
§4.2 明确写的过滤条件是 `dept_id in [...]`。所以它只存不查，
存成 JSON 文本就好，不引 sqlite 的 JSON1 扩展依赖。

【表结构的两处刻意设计】
  1. `idx_chunk_scope (kb_id, dept_id)`：检索的候选集就是按这两列筛的，
     复合索引让这一步变成范围扫描，而不是全表扫完再过滤。
  2. `segment_id` 由 kb-ai 生成且**确定性**（见 `segment_id_for`），
     这样"重建索引"重跑同一份文档会得到同一批 ID，不会每次插一批新的。
"""

from __future__ import annotations

import json
import sqlite3
import time
from pathlib import Path
from typing import Any, Sequence


def segment_id_for(doc_id: str, index_version: int, chunk_index: int) -> str:
    """切片的对外 ID。

    这是**待定项 ②（`segmentId` 是哪个 ID 空间）的答案候选**：由 Python 生成。
    形态 `{docId}-{indexVersion}-{chunkIndex}` 的好处是：

      - **确定性**：重跑同一份文档、同一个版本，得到的 ID 完全一样 ——
        `ai_retrieval_log.segment_ids` 里的历史值不会因为重跑而指向别的东西；
      - **可回查**：Java 拿它就能知道"哪个文档的第几个切片"，不必存映射表；
      - **不冲突**：`index_version` 进了 ID，重建索引前后的切片不会撞号。

    反面（向量库自己生成 UUID）的代价是 Java 必须额外存一份映射，
    而映射表一旦和向量库不一致，bad case 回溯就失效 —— 那正是 ② 要防的事。

    这个决定要回填到权威文档 §4.2，并请 Python/Java 两侧一起确认。
    """
    return f"{doc_id}-{index_version}-{chunk_index}"


_SCHEMA = """
CREATE TABLE IF NOT EXISTS chunk (
    segment_id    TEXT    PRIMARY KEY,
    doc_id        TEXT    NOT NULL,
    kb_id         TEXT    NOT NULL,
    doc_title     TEXT,
    heading_path  TEXT,
    page_no       INTEGER,
    dept_id       TEXT    NOT NULL,
    acl_dept_ids  TEXT    NOT NULL DEFAULT '[]',
    chunk_index   INTEGER NOT NULL,
    index_version INTEGER NOT NULL,
    ocr           INTEGER NOT NULL DEFAULT 0,
    content       TEXT    NOT NULL,
    char_count    INTEGER NOT NULL,
    created_at    TEXT    NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_chunk_scope ON chunk (kb_id, dept_id);
CREATE INDEX IF NOT EXISTS idx_chunk_doc   ON chunk (doc_id, index_version);
"""


def connect(db_path: Path) -> sqlite3.Connection:
    """开一个连接。

    每次调用开新连接、用完就关（本项目的数据量下开销可忽略），
    省掉"连接要不要跨线程共享"这类问题 —— FastAPI 的同步路由跑在线程池里，
    共享连接会撞出 `SQLite objects created in a thread can only be used in that same thread`。
    """
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(db_path, timeout=10.0)
    conn.row_factory = sqlite3.Row
    # WAL：**这是本模块最要紧的一行**。ingest 写库时检索仍能读，
    # 否则每篇文档处理好的一瞬间，并发的检索请求会撞 SQLITE_BUSY。
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    return conn


def init_schema(db_path: Path) -> None:
    with connect(db_path) as conn:
        conn.executescript(_SCHEMA)


def replace_document(
    db_path: Path,
    doc_id: str,
    index_version: int,
    chunks: Sequence[dict[str, Any]],
) -> int:
    """用新版本覆盖某个文档的全部切片，**并清掉它的其它版本**。

    为什么旧版本要删：§3.7.1 的 `indexVersion` 是给"新旧隔离与清理"用的。
    留着旧版本会让检索同时召回同一段落的两个版本（内容几乎一样、分数互相挤占 topK），
    看起来像"检索结果有重复"。删除是幂等的（先删后插，不是追加）。

    整个过程在一个事务里：中途失败就整体回滚，不会留下"删了旧的但新的没进去"的空档。
    """
    now = time.strftime("%Y-%m-%d %H:%M:%S")
    with connect(db_path) as conn:
        conn.execute("DELETE FROM chunk WHERE doc_id = ?", (doc_id,))
        conn.executemany(
            """
            INSERT INTO chunk (segment_id, doc_id, kb_id, doc_title, heading_path, page_no,
                               dept_id, acl_dept_ids, chunk_index, index_version, ocr,
                               content, char_count, created_at)
            VALUES (:segment_id, :doc_id, :kb_id, :doc_title, :heading_path, :page_no,
                    :dept_id, :acl_dept_ids, :chunk_index, :index_version, :ocr,
                    :content, :char_count, :created_at)
            """,
            [
                {
                    "segment_id": chunk["segment_id"],
                    "doc_id": doc_id,
                    "kb_id": chunk["kb_id"],
                    "doc_title": chunk.get("doc_title"),
                    "heading_path": chunk.get("heading_path"),
                    "page_no": chunk.get("page_no"),
                    "dept_id": chunk["dept_id"],
                    "acl_dept_ids": json.dumps(chunk.get("acl_dept_ids") or [], ensure_ascii=False),
                    "chunk_index": chunk["chunk_index"],
                    "index_version": index_version,
                    "ocr": 1 if chunk.get("ocr") else 0,
                    "content": chunk["content"],
                    "char_count": len(chunk["content"]),
                    "created_at": now,
                }
                for chunk in chunks
            ],
        )
    return len(chunks)


def purge_document(db_path: Path, doc_id: str) -> int:
    """删掉一个文档的全部切片（删文档时用）。返回删掉的行数。"""
    with connect(db_path) as conn:
        cursor = conn.execute("DELETE FROM chunk WHERE doc_id = ?", (doc_id,))
        return cursor.rowcount


def visible_rows(
    db_path: Path,
    dept_ids: Sequence[str],
    kb_ids: Sequence[str],
) -> list[sqlite3.Row]:
    """取出**当前用户可见**的全部切片。这就是本服务的"检索层候选集"。

    **两个集合的含义（这一点两边必须一致，否则会过宽或过窄）**：

      - `dept_ids`（Java 传下来的）：当前用户**可见的部门**，口径是
        「自身部门 + 全部严格祖先」（见 Java 的 `KbPermissionService#accessibleDeptIds`）。
        注意它已经包含祖先，所以"文档挂在祖先部门、用户是子部门"这种情况天然命中。
      - `kb_ids`：当前用户**可见的知识库**（Java 已与用户可见集合求过交集）。

    **过滤只按 `dept_id`，不用 `acl_dept_ids`**：§4.2 原文给的过滤表达式就是
    `dept_id in [...]`，而 `acl_dept_ids` 在 §4.1 里只被要求"写入元数据"。
    在 Java 侧的上传接口落地、把 `aclDeptIds` 到底怎么算定下来之前，
    拿它参与过滤是**往宽的方向猜** —— 猜宽了就是泄漏，猜窄了是少召回，
    而"按文档写的来"两边都不用猜。这一条记在 kb-ai/README 的「待定」一节。

    调用方**必须先保证两个集合都非空**（见 api/retrieve.py 的短路）。
    这里也**显式**再挡一次，不依赖 SQL。

    【为什么不能指望 SQL 兜住（这条注释原先写反了）】
    原注释说"传空进来会被 SQL 的 `IN ()` 拒绝"—— 实测**不是**：
    SQLite 接受 `IN ()` 并返回 0 行（`SELECT * FROM t WHERE a IN ()` → `[]`）。
    也就是说空集合在 SQLite 下"碰巧"得到正确结果，但那是数据库的宽容，
    而 MySQL 对 `IN ()` 直接报语法错误（1064）—— 一句话：同一个空集合，
    在 SQLite 上是"安静的空结果"、在 MySQL 上是 500。这种随数据库而变的行为
    不能当成安全边界，所以改成显式返回 []。

    这也是"变异验证"暴露出来的：把 `api/retrieve.py` 的短路删掉，
    端到端用例照样全绿（因为这里还有一层），单层被破坏**观测不到** ——
    于是两层各自要有一条直接断言（见 tests/test_store.py 的
    `test_visible_rows_is_fail_closed_on_empty_scope`）。
    """
    if not dept_ids or not kb_ids:
        # 空集合的语义是"没有任何可见范围" → 空结果。绝不能解读成"不过滤"。
        return []

    dept_placeholders = ",".join("?" for _ in dept_ids)
    kb_placeholders = ",".join("?" for _ in kb_ids)
    sql = (
        "SELECT * FROM chunk "
        f"WHERE kb_id IN ({kb_placeholders}) AND dept_id IN ({dept_placeholders}) "
        "ORDER BY doc_id, chunk_index"
    )
    with connect(db_path) as conn:
        return list(conn.execute(sql, [*kb_ids, *dept_ids]))


def count_document(db_path: Path, doc_id: str) -> int:
    with connect(db_path) as conn:
        row = conn.execute("SELECT COUNT(*) AS n FROM chunk WHERE doc_id = ?", (doc_id,)).fetchone()
        return int(row["n"]) if row else 0


def summary(db_path: Path) -> dict[str, int]:
    """给健康检查/排查用的一眼全貌。"""
    with connect(db_path) as conn:
        row = conn.execute(
            "SELECT COUNT(*) AS chunks, COUNT(DISTINCT doc_id) AS docs, COUNT(DISTINCT kb_id) AS kbs FROM chunk"
        ).fetchone()
    if row is None:
        return {"chunks": 0, "docs": 0, "kbs": 0}
    return {"chunks": int(row["chunks"]), "docs": int(row["docs"]), "kbs": int(row["kbs"])}
