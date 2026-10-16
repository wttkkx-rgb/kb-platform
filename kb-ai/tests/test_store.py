"""存储层：切片落库、版本覆盖、**权限过滤**。

本文件里最值钱的是 `test_visible_rows_filters_by_dept` 那条 ——
它是"§4.2 的权限过滤真的生效了"这个结论的最小证据。缺了它，
"过滤落在检索层"就只是注释里的一句话。
"""

from __future__ import annotations

from app.store import db
from tests.conftest import insert_chunk


def test_replace_document_is_idempotent_and_drops_other_versions(db_path):
    """同一个文档写两次：只留最新一次的内容，且**旧版本被清掉**。

    旧版本留着会让检索同时召回同一段落的两个版本（内容几乎一样、互相挤占 topK），
    表现是"检索结果有重复"—— 很难判断是数据问题还是排序问题。
    """
    # 两次必须显式给同一个 doc_id —— 这条用例验的正是"同一文档的版本覆盖"，
    # 而 insert_chunk 的默认 doc_id 是按 segment_id 派生的（避免互相覆盖）。
    insert_chunk(db_path, "9001-1-0", doc_id="9001", content="第一版内容", index_version=1)
    insert_chunk(db_path, "9001-2-0", doc_id="9001", content="第二版内容", index_version=2)

    rows = db.visible_rows(db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert len(rows) == 1
    assert rows[0]["content"] == "第二版内容"
    assert rows[0]["index_version"] == 2


def test_visible_rows_filters_by_dept(db_path):
    """★ 权限过滤的反向验证。

    1001 部门的切片，用 1002 部门的 deptIds 必须**查不到**。
    这条断言的方向很重要：只验"能查到"的用例，在"过滤条件被整个去掉"时**照样会绿**
    （因为能查到的东西本来就查得到）。只有反向这条能钉住过滤真的存在。
    """
    insert_chunk(db_path, "seg-a", dept_id="1001", content="只有 1001 部门能看的内容")

    visible = db.visible_rows(db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert [row["segment_id"] for row in visible] == ["seg-a"]

    hidden = db.visible_rows(db_path, dept_ids=["1002"], kb_ids=["5001"])
    assert hidden == [], "别的部门的切片被查出来了 —— 权限过滤没生效"


def test_visible_rows_filters_by_kb(db_path):
    """知识库维度的过滤同样要能反向钉住。"""
    insert_chunk(db_path, "seg-kb1", kb_id="5001")
    insert_chunk(db_path, "seg-kb2", kb_id="5002")

    rows = db.visible_rows(db_path, dept_ids=["1001"], kb_ids=["5002"])
    assert [row["segment_id"] for row in rows] == ["seg-kb2"]


def test_visible_rows_requires_both_sets(db_path):
    """两个集合是**并列**条件（AND），不是任一命中。

    Java 侧传下来的两个集合是"可见部门"与"可见知识库"，两者是同时成立的关系。
    写成 OR 会让"我只能看 A 部门"的人拿到 B 部门里某个他碰巧有权限的库的切片。
    """
    insert_chunk(db_path, "seg-ok", kb_id="5001", dept_id="1001")
    insert_chunk(db_path, "seg-other-dept", kb_id="5001", dept_id="1002")
    insert_chunk(db_path, "seg-other-kb", kb_id="5002", dept_id="1001")

    rows = db.visible_rows(db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert [row["segment_id"] for row in rows] == ["seg-ok"]


def test_segment_id_is_deterministic():
    """切片 ID 必须可复现 —— 它是待定项 ② 的答案候选（由 Python 生成、确定性）。

    重跑同一份文档、同一个 index_version 必须得到同一批 ID，
    否则 `ai_retrieval_log.segment_ids` 里的历史值会指向不存在的切片。
    """
    first = db.segment_id_for("9001", 2, 7)
    second = db.segment_id_for("9001", 2, 7)
    assert first == second == "9001-2-7"
    assert db.segment_id_for("9001", 3, 7) != first, "index_version 必须进 ID，否则重建索引会撞号"


def test_visible_rows_is_fail_closed_on_empty_scope(db_path):
    """★ 空范围 → 空结果。

    【这条断言为什么还不够，见下一条】SQLite 容忍 `IN ()`（返回 0 行），
    所以把存储层的特判删掉，本断言**照样绿** —— 结果是数据库给的，不是代码给的。
    真正钉住"这一层做了特判"的是
    `test_visible_rows_does_not_query_when_scope_is_empty`。
    """
    insert_chunk(db_path, "seg-1", dept_id="1001", kb_id="5001")

    assert db.visible_rows(db_path, dept_ids=["1001"], kb_ids=[]) == []
    assert db.visible_rows(db_path, dept_ids=[], kb_ids=["5001"]) == []


def test_visible_rows_does_not_query_when_scope_is_empty(db_path, monkeypatch):
    """★ 空范围 → **连库都不查**（这一层独有的可观测）。

    【为什么必须有这条】上面那条只断言"返回空列表"，而 SQLite 对 `IN ()`
    是宽容的：实测 `SELECT * FROM t WHERE a IN ()` → `[]`。
    也就是说删掉存储层特判后，空范围照样返回空列表，那条断言**不可证伪**。
    而 MySQL 对 `IN ()` 直接报语法错误（1064）—— 同一个空集合在 SQLite 上是
    安静的空结果、在 MySQL 上是 500。这种"随数据库而变"的东西不能算安全边界，
    所以特判要显式存在，并且用"有没有去查库"来钉。

    变异验证：删掉 `db.visible_rows` 里的空集合特判（M10），本断言立刻红。
    """
    calls: list[object] = []
    real_connect = db.connect

    def spy(path):
        calls.append(path)
        return real_connect(path)

    monkeypatch.setattr(db, "connect", spy)

    assert db.visible_rows(db_path, dept_ids=["1001"], kb_ids=[]) == []
    assert db.visible_rows(db_path, dept_ids=[], kb_ids=["5001"]) == []
    assert calls == [], "空范围不该去查库 —— 说明该层的空集合特判被删掉了"


def test_purge_document_removes_all_chunks(db_path):
    insert_chunk(db_path, "seg-1", doc_id="9001")
    insert_chunk(db_path, "seg-2", doc_id="9002")

    assert db.purge_document(db_path, "9001") == 1
    remaining = db.visible_rows(db_path, dept_ids=["1001"], kb_ids=["5001"])
    assert [row["segment_id"] for row in remaining] == ["seg-2"]
