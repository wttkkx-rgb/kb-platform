"""`GET /ai/segment/{segmentId}`（§3.5.11 的后端）。

【这个文件在防什么】
它是"点开引用看原文"这条路唯一的取数入口。三类错都会让用户看到的不是原文：
  1. 404 与 200 混了 —— 切片不存在时返回 200 + 空正文，Java 那边就没法区分
     "这段就是空的"（不可能，空切片在 ingest 阶段被拒）和"这个 ID 已经失效了"
     （重建索引之后旧 ID 查不到，是正常的）；
  2. 字段名写错一个字母 —— Java 的 `AiSegment` 反序列化时**静默**得到 null，
     引用卡片上"页码"和"标题路径"直接消失，不报任何错；
  3. 把不存在的 segmentId 当 500 —— 那是可预期的业务状态，不是服务故障。

【为什么不在这里测"权限过滤"】
这个接口**不做**权限过滤，规则在 Java（`/api/doc/{id}/segments/{segmentId}`
先 requireRead 再转调）。在这里加一条"按 dept 过滤"的断言，等于把可见性规则
复制成两份 —— 而 `visible_rows` 的注释反复强调只能有一个入口。
这一条由 `tools/verify/doc_upload.py` 的 H 组在真机上验（越权账号直打 Java 接口）。
"""

from __future__ import annotations

from tests.conftest import insert_chunk


def test_segment_returns_content_and_locators(client, db_path):
    insert_chunk(
        db_path, "doc-9-1-0",
        content="第 3.2 节：年假按工龄计算。",
        heading_path="员工手册 > 第三章 考勤 > 3.2 年假",
        page_no=18,
    )

    resp = client.get("/ai/segment/doc-9-1-0")

    assert resp.status_code == 200
    body = resp.json()
    assert body["segmentId"] == "doc-9-1-0"
    assert body["docId"] == "doc-doc-9-1-0"  # insert_chunk 的默认派生规则
    assert body["content"] == "第 3.2 节：年假按工龄计算。"
    # 这两条是引用溯源的全部价值：没有它们，用户只看到一段不知道出自哪里的字
    assert body["headingPath"] == "员工手册 > 第三章 考勤 > 3.2 年假"
    assert body["pageNo"] == 18


def test_segment_not_found_is_404_with_machine_readable_error(client):
    resp = client.get("/ai/segment/no-such-segment")

    assert resp.status_code == 404
    body = resp.json()
    # error 字段是给人排查用的；Java 只看状态码（非 2xx → 40002），
    # 但它自己要在这里把 404 翻译成 10004，所以两边都不能含糊
    assert body["error"] == "segment_not_found"
    assert "no-such-segment" in body["message"]


def test_segment_scores_are_null_not_zero(client, db_path):
    insert_chunk(db_path, "doc-7-1-0", content="x")

    body = client.get("/ai/segment/doc-7-1-0").json()

    # 分数是"某一次检索给这一段的打分"，单独取原文没有检索上下文。
    # 如实留空 —— 填 0.0 会让前端把它显示成"相似度 0"，那是假信息。
    for field in ("score", "vectorScore", "bm25Score", "rerankScore"):
        assert body[field] is None, field


def test_segment_takes_the_exact_id_not_a_prefix(client, db_path):
    """`doc-1-1-0` 与 `doc-1-1-01` 是两条切片 —— 按前缀/模糊匹配会取错。

    【插入顺序是刻意的】先插长的那条、再插短的那条。SQLite 全表扫按 rowid（插入顺序）
    返回，所以一旦有人把 `= ?` 改成 `LIKE ? || '%'`，查 `doc-1-1-0` 会先命中
    `doc-1-1-01`（它是先插的），这条用例才会红。
    反过来先插短的话，前缀匹配也能碰巧返回正确的那行，断言就变成了一条**假绿**
    —— 这正是 `tools/mutate_segment.py` 的 M1 第一次跑出来"没变红"的原因。
    """
    insert_chunk(db_path, "doc-1-1-01", content="长的那条", chunk_index=1)
    insert_chunk(db_path, "doc-1-1-0", content="短的那条")

    assert client.get("/ai/segment/doc-1-1-0").json()["content"] == "短的那条"
    assert client.get("/ai/segment/doc-1-1-01").json()["content"] == "长的那条"


def test_segment_is_gone_after_purge(client, db_path):
    """删文档/删库清完切片之后，旧 segmentId 必须查不到。

    这是"两个地方都要清干净"的闭环：Java 侧的记录没了、kb-ai 的切片也没了，
    而引用卡片上那个旧 ID 不该还能读到正文 —— 否则等于绕过了删除。
    """
    from app.config import get_settings

    insert_chunk(db_path, "doc-5-1-0", kb_id="5005", content="要被删掉的内容")
    assert client.get("/ai/segment/doc-5-1-0").status_code == 200

    purge = client.post(
        "/ai/purge",
        json={"kbId": "5005"},
        headers={"X-Internal-Token": get_settings().internal_token},
    )
    assert purge.status_code == 200
    assert purge.json()["deletedChunks"] == 1

    assert client.get("/ai/segment/doc-5-1-0").status_code == 404
