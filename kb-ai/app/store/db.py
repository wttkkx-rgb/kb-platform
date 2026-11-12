"""切片库（sqlite）。

【为什么是 sqlite，不是 Chroma / Qdrant / Milvus】
本轮（2026-10-16 拍板）连 embedding 都还没接，谈向量库为时过早；而**切片元数据与正文
现在就必须有地方放** —— 不然 ingest 打通了也没东西可查。sqlite 是标准库自带、
零部署、单文件，正好够用，而且它能把"权限过滤"这件事讲清楚（一条 WHERE，可读可验）。

【向量存哪（2026-10-23 定案）：`chunk.vector` 一列 BLOB，不单独建表】
理由写在 `app/store/vector.py` 的模块注释里：本机数据量级下暴力余弦毫秒级完成，
同库同事务能保证"切片 + 向量"一起进一起出；换真向量库时整列迁出即可。
老库的 `chunk` 表没有这一列 —— `init_schema` 里的 `_ensure_vector_column`
用一次 `ALTER TABLE` 补上（SQLite 的 `CREATE TABLE IF NOT EXISTS` 不会加列）。
`vector` 为 NULL 的行 = embedding 未配置时期建的切片，向量通道自动跳过它们。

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
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterator, Sequence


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
    created_at    TEXT    NOT NULL,
    vector        BLOB
);
CREATE INDEX IF NOT EXISTS idx_chunk_scope ON chunk (kb_id, dept_id);
CREATE INDEX IF NOT EXISTS idx_chunk_doc   ON chunk (doc_id, index_version);
CREATE TABLE IF NOT EXISTS document_index (
    doc_id        TEXT PRIMARY KEY,
    index_version INTEGER NOT NULL
);
"""


@contextmanager
def connect(db_path: Path) -> Iterator[sqlite3.Connection]:
    """开一个连接。

    每次调用开新连接、用完就关（本项目的数据量下开销可忽略），
    省掉"连接要不要跨线程共享"这类问题 —— FastAPI 的同步路由跑在线程池里，
    共享连接会撞出 `SQLite objects created in a thread can only be used in that same thread`。
    """
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(db_path, timeout=10.0)
    try:
        conn.row_factory = sqlite3.Row
        # WAL：**这是本模块最要紧的一行**。ingest 写库时检索仍能读，
        # 否则每篇文档处理好的一瞬间，并发的检索请求会撞 SQLITE_BUSY。
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA synchronous=NORMAL")
        # SQLite's context manager commits/rolls back, but does not close.
        # Keep transaction semantics and release the handle on every exit path.
        with conn:
            yield conn
    finally:
        conn.close()


def init_schema(db_path: Path) -> None:
    with connect(db_path) as conn:
        conn.executescript(_SCHEMA)
        conn.execute("BEGIN IMMEDIATE")
        _ensure_vector_column(conn)
        # 老库从现存切片补水位；空切片/清理后仍保留已有水位，重复启动不能降级。
        conn.execute("""
            INSERT INTO document_index (doc_id, index_version)
            SELECT doc_id, MAX(index_version) FROM chunk GROUP BY doc_id
            ON CONFLICT(doc_id) DO UPDATE SET
                index_version = MAX(document_index.index_version, excluded.index_version)
        """)


def _ensure_vector_column(conn: sqlite3.Connection) -> None:
    """给老库补 `vector` 列。

    `CREATE TABLE IF NOT EXISTS` 只建不存在的表，**不会**给已存在的表加列 ——
    2026-10-16~23 之间建的库都没有这一列。`ALTER TABLE ... ADD COLUMN` 幂等
    无法表达，所以先查 `PRAGMA table_info` 再决定加不加。
    """
    columns = {row["name"] for row in conn.execute("PRAGMA table_info(chunk)")}
    if "vector" not in columns:
        conn.execute("ALTER TABLE chunk ADD COLUMN vector BLOB")


class StaleIndexVersion(ValueError):
    """旧任务不能覆盖已提交的新版本；调用方必须如实报告未写入。"""


def replace_document(
    db_path: Path,
    doc_id: str,
    index_version: int,
    chunks: Sequence[dict[str, Any]],
    *,
    write_guard=None,
) -> int:
    """用新版本覆盖某个文档的全部切片，**并清掉它的其它版本**。

    为什么旧版本要删：§3.7.1 的 `indexVersion` 是给"新旧隔离与清理"用的。
    留着旧版本会让检索同时召回同一段落的两个版本（内容几乎一样、分数互相挤占 topK），
    看起来像"检索结果有重复"。删除是幂等的（先删后插，不是追加）。

    整个过程在一个事务里：中途失败就整体回滚，不会留下"删了旧的但新的没进去"的空档。
    版本比较和写入持有同一个 SQLite 写锁，多 worker 不会先查到旧水位再覆盖。
    同版本仍允许幂等重跑；空切片也推进水位，purge 不删除水位。
    """
    now = time.strftime("%Y-%m-%d %H:%M:%S")
    with connect(db_path) as conn:
        conn.execute("BEGIN IMMEDIATE")
        if write_guard is not None:
            write_guard(conn)
        current = conn.execute(
            "SELECT MAX(index_version) FROM ("
            "SELECT index_version FROM document_index WHERE doc_id = ? UNION ALL "
            "SELECT index_version FROM chunk WHERE doc_id = ?)",
            (doc_id, doc_id),
        ).fetchone()[0]
        if current is not None and index_version < current:
            raise StaleIndexVersion(
                f"stale index version: docId={doc_id}, requested={index_version}, current={current}"
            )
        conn.execute(
            "INSERT INTO document_index (doc_id, index_version) VALUES (?, ?) "
            "ON CONFLICT(doc_id) DO UPDATE SET index_version = excluded.index_version",
            (doc_id, index_version),
        )
        conn.execute("DELETE FROM chunk WHERE doc_id = ?", (doc_id,))
        conn.executemany(
            """
            INSERT INTO chunk (segment_id, doc_id, kb_id, doc_title, heading_path, page_no,
                               dept_id, acl_dept_ids, chunk_index, index_version, ocr,
                               content, char_count, created_at, vector)
            VALUES (:segment_id, :doc_id, :kb_id, :doc_title, :heading_path, :page_no,
                    :dept_id, :acl_dept_ids, :chunk_index, :index_version, :ocr,
                    :content, :char_count, :created_at, :vector)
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
                    "vector": chunk.get("vector"),
                }
                for chunk in chunks
            ],
        )
    return len(chunks)


@dataclass(frozen=True)
class PurgeResult:
    """一次清除的结果。

    `segment_ids` 只是为了让调用方顺手丢掉分词缓存，**不进 HTTP 契约** ——
    它可能很长（清整库时是那个库的全部切片），回给 Java 没有任何用处。
    """

    deleted_chunks: int
    matched_docs: int
    segment_ids: tuple[str, ...]


def purge_kb(db_path: Path, kb_id: str, doc_ids: Sequence[str] | None = None) -> PurgeResult:
    """删掉某个知识库下的切片；给了 `doc_ids` 就只删这些文档。

    【为什么 `kb_id` 必填，即使调用方只删一个文档】
    原先这里是 `purge_document(db_path, doc_id)` —— 只按 doc_id 删。那是个**跨库口子**：
    只要同一个 doc_id 出现在两个库里（重建索引换了归属、或数据被手工挪过），
    删 A 库的文档会顺手清掉 B 库的切片，而调用方毫无察觉。
    doc_id 是 Java 雪花号、眼下全库唯一，所以"目前撞不上"；
    但把一条只靠"目前撞不上"成立的条件写进契约是不行的，于是加 kb_id 做双条件收窄。
    代价是多传一个字段，收益是删错方向的概率从"取决于 ID 生成器"变成 0。

    【`doc_ids=None` 与 `doc_ids=[]` 是两件事，不要合并】
      - `None`（请求里省略 `docIds`）= 清整库，对应"删知识库"；
      - `[]`（请求里显式给了空数组）= **一行都不删**，返回 0/0。
    后者是 fail-safe 方向：Java 侧若因为 bug 传了个空数组，而这里把空当成"整库"，
    就会把那个库里**还活着的文档**一起清掉 —— 症状是"删了一个文档，整个库都检索不到了"。
    反过来理解成"什么都不删"最多留一批孤儿切片，重新调一次就清掉了。

    【幂等：删不到任何行也是成功（0/0），不报 404】
    调用方在 `AfterCommit` 里调它、失败只记日志，重试是唯一补救手段。
    把"已经没有可删的了"报成失败，会让每轮重试再失败一次，日志里全是噪声，
    而真正的故障（连不上 kb-ai）反而被埋掉。

    【`deleted_chunks` 取 DELETE 的 rowcount，不取预先 COUNT 的值】
    两者在同一个事务里本该相等；取 rowcount 是因为它才是"真的删掉了几行"。
    `matched_docs` 只能靠删前查一次，而既然要查，就把 `segment_id` 一起取出来 ——
    清完顺手丢分词缓存（`bm25.invalidate`），与 ingest 覆盖写库时同一套做法。
    """
    cleaned: list[str] = []
    if doc_ids is not None:
        # 去重 + 丢空串：空的 doc_id 在 SQL 里永远匹配不上，留着只让占位符多一个。
        cleaned = [item for item in dict.fromkeys(d.strip() for d in doc_ids) if item]
        if not cleaned:
            return PurgeResult(0, 0, ())

    where = "kb_id = ?"
    params: list[Any] = [kb_id]
    if cleaned:
        where += f" AND doc_id IN ({','.join('?' for _ in cleaned)})"
        params.extend(cleaned)

    with connect(db_path) as conn:
        # 先查再删，同一个连接 = 同一个事务：中途失败整体不生效，不会删一半。
        rows = conn.execute(f"SELECT segment_id, doc_id FROM chunk WHERE {where}", params).fetchall()
        if not rows:
            return PurgeResult(0, 0, ())

        segment_ids = tuple(row["segment_id"] for row in rows)
        matched_docs = len({row["doc_id"] for row in rows})
        deleted = conn.execute(f"DELETE FROM chunk WHERE {where}", params).rowcount

    return PurgeResult(int(deleted), matched_docs, segment_ids)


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


def get_chunk(db_path: Path, segment_id: str) -> sqlite3.Row | None:
    """按 `segment_id` 取一条切片（含正文）。取不到返回 `None`。

    【为什么这里**不做**权限过滤】
    与 `/ai/retrieve` 同一个口径：本服务不知道"是谁在问"，可见范围由 Java 算好传下来
    （retrieve 传 `deptIds` / `kbIds`）。`/ai/segment` 是 §3.5.11 的后端，
    调用方只有 Java 的 `AiClient`，而 Java 在调之前已经校验过两件事：
    「这个人对这份文档所属的库有没有 READ」和「这个 segmentId 配不配这个 docId」。
    在这里再猜一遍可见范围只会造成两套规则 —— 那正是 `visible_rows` 的注释反复强调的
    "可见性判定只能有一个入口"。

    【为什么不用 `visible_rows` 挑一遍再找】
    那要先把整个可见范围的切片全读出来（十万级）再筛一条，代价完全是白付的。
    """
    with connect(db_path) as conn:
        return conn.execute(
            "SELECT * FROM chunk WHERE segment_id = ?", (segment_id,)
        ).fetchone()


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
