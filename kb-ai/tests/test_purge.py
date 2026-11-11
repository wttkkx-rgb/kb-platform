"""`POST /ai/purge` —— 删文档 / 删库时清切片的接口。

【这个文件里最值钱的两条】
  - `test_purge_does_not_touch_same_doc_id_in_another_kb`：
    同一个 doc_id 出现在另一个库时**不能**被顺手删掉。这是 `kb_id` 双条件收窄的
    唯一证据 —— 去掉 `AND kb_id = ?` 之后，只有它会红。
  - `test_purge_empty_doc_ids_deletes_nothing`：
    `docIds: []` 必须理解成"什么都不删"，而不是"没给 docIds = 整库"。
    理解反了的症状是"删一个文档，整个库都检索不到了"，而且请求本身完全合法。

反方向的（"删了之后检索不到了"）也要有一条，见
`test_purged_document_is_no_longer_retrievable` —— 只验"库里行数变 0"的话，
"行还在、只是检索路径不看它了"这种情况观测不到。
"""

from __future__ import annotations

from app.config import get_settings
from app.store import bm25, db
from tests.conftest import insert_chunk


def _token() -> str:
    """从配置读，而不是把字面量再抄一遍 —— 抄一遍就成了"测试自己和自己对答案"。"""
    return get_settings().internal_token


def _purge(client, **overrides):
    """带正确 token 调 purge。`docIds` 不传 = 请求体里没有这个键（= 清整库）。"""
    payload: dict = {"kbId": "5001"}
    payload.update(overrides)
    return client.post("/ai/purge", json=payload, headers={"X-Internal-Token": _token()})


def _insert_raw(
    db_path,
    *,
    segment_id: str,
    doc_id: str,
    kb_id: str = "5001",
    dept_id: str = "1001",
    content: str = "员工每年享有五天年假。",
) -> None:
    """直接插一行，**不用 conftest.insert_chunk**。

    因为 `insert_chunk` 走的是 `db.replace_document`，它会先
    `DELETE FROM chunk WHERE doc_id = ?` —— 那一步不看 kb_id。
    于是"同一个 doc_id 落在两个库里"这个前置状态**用夹具根本造不出来**，
    而它正是本文件最要紧那条断言要验的东西。这个坑本身值得记一笔：
    夹具帮你省掉的前置条件，恰恰可能是被测行为的前提。
    """
    with db.connect(db_path) as conn:
        conn.execute(
            "INSERT INTO chunk (segment_id, doc_id, kb_id, doc_title, heading_path, page_no,"
            " dept_id, acl_dept_ids, chunk_index, index_version, ocr, content, char_count, created_at)"
            " VALUES (?, ?, ?, ?, NULL, NULL, ?, '[]', 0, 1, 0, ?, ?, '2026-10-19 00:00:00')",
            (segment_id, doc_id, kb_id, f"文档 {doc_id}", dept_id, content, len(content)),
        )


# ============================== 鉴权 ==============================

def test_purge_requires_internal_token(client, db_path):
    """没带 token → 401，且**一行都没删**。

    只断言状态码是不够的：`raise` 之前就删了库、然后再报 401 的写法，
    在只看状态码的测试里完全看不出来。所以两条一起断言。
    """
    insert_chunk(db_path, "seg-keep", doc_id="9001")

    # Use a separate client without the authenticated fixture's default headers.
    from fastapi.testclient import TestClient
    with TestClient(client.app) as anonymous:
        response = anonymous.post("/ai/purge", json={"kbId": "5001"})

    assert response.status_code == 401, response.text
    assert response.json()["error"] == "unauthorized"
    assert db.count_document(db_path, "9001") == 1, "鉴权没过却已经把数据删了"


def test_purge_rejects_wrong_token(client, db_path):
    insert_chunk(db_path, "seg-keep", doc_id="9001")

    response = client.post(
        "/ai/purge", json={"kbId": "5001"}, headers={"X-Internal-Token": "wrong-token-but-long-enough"}
    )

    assert response.status_code == 401, response.text
    assert db.count_document(db_path, "9001") == 1


def test_purge_accepts_non_ascii_token_without_500(client):
    """请求头里出现非 ASCII **字节**时，结果必须是 401，不能是 500。

    【为什么这里用 bytes 字面量，而不是写一个中文 token】
    第一次写这条用例时用的是 `headers={"X-Internal-Token": "中文密钥"}`，
    结果在 httpx 那一层就炸了：`UnicodeEncodeError: 'ascii' codec can't encode`——
    **请求根本没发出去**，被测代码一行没跑。这本身是个有用的结论：
    正常客户端（httpx / JDK HttpClient / 浏览器）连发都发不出非 ASCII 的头。
    但服务端不能假设"客户端一定守法"：头部字节由 Starlette 按 latin-1 解码，
    所以 `b"caf\\xe9"` 到服务端就成了非 ASCII 的 `str` "café"。

    【钉的是什么】
    `secrets.compare_digest` 对 `str` 只接受 ASCII，遇到非 ASCII **抛 TypeError**
    → 500 + 一条跟问题无关的异常栈（排查的人会去翻 purge 的逻辑，其实只是编码）。
    实现里先把两边 `encode("utf-8")` 就是为了这个。
    变异验证：去掉那次 encode，本断言从 401 变 500。
    """
    response = client.post(
        "/ai/purge", json={"kbId": "5001"}, headers={"X-Internal-Token": b"caf\xe9-not-a-real-token"}
    )

    assert response.status_code == 401, response.text
    assert response.json()["error"] == "unauthorized"


# =========================== 两种粒度 ===========================

def test_purge_whole_kb_leaves_other_kbs_alone(client, db_path):
    """省略 docIds = 清整库：删掉该库全部切片，另一个库一行不动。"""
    insert_chunk(db_path, "seg-a1", doc_id="9001", kb_id="5001")
    insert_chunk(db_path, "seg-a2", doc_id="9002", kb_id="5001")
    insert_chunk(db_path, "seg-b1", doc_id="9003", kb_id="5002")

    response = _purge(client)  # 不带 docIds

    assert response.status_code == 200, response.text
    assert response.json() == {"deletedChunks": 2, "matchedDocs": 2}
    assert db.count_document(db_path, "9001") == 0
    assert db.count_document(db_path, "9002") == 0
    assert db.count_document(db_path, "9003") == 1, "另一个库的切片被删掉了"


def test_purge_specific_docs_keeps_siblings(client, db_path):
    """给了 docIds 就只删这些文档，同库的其它文档必须留着。"""
    insert_chunk(db_path, "seg-a1", doc_id="9001", kb_id="5001")
    insert_chunk(db_path, "seg-a2", doc_id="9002", kb_id="5001")

    response = _purge(client, docIds=["9001"])

    assert response.json() == {"deletedChunks": 1, "matchedDocs": 1}
    assert db.count_document(db_path, "9001") == 0
    assert db.count_document(db_path, "9002") == 1


# ==================== ★ 跨库同 doc_id 不误删 ====================

def test_purge_does_not_touch_same_doc_id_in_another_kb(client, db_path):
    """★ 反向验证：`kb_id` 那个条件真的在 WHERE 里。

    同一个 doc_id 落在两个库里（现实中会出现：文档被挪库、或数据被手工修过），
    删 A 库的这篇文档时，B 库的同名行**必须留着**。

    去掉 `purge_kb` 里的 `AND kb_id = ?` 之后，本断言立刻红（其余用例全绿）——
    也就是说，"只按 doc_id 删"这个曾经存在的实现方式，只有这一条能发现。
    """
    _insert_raw(db_path, segment_id="seg-kb1", doc_id="9001", kb_id="5001")
    _insert_raw(db_path, segment_id="seg-kb2", doc_id="9001", kb_id="5002")

    response = _purge(client, kbId="5001", docIds=["9001"])

    assert response.json() == {"deletedChunks": 1, "matchedDocs": 1}
    remaining = db.visible_rows(db_path, dept_ids=["1001"], kb_ids=["5002"])
    assert [row["segment_id"] for row in remaining] == ["seg-kb2"], "跨库的同名文档被一起删了"


# ======================= 幂等 / 空数组的语义 =======================

def test_purge_is_idempotent(client, db_path):
    """删第二次返 0/0，**仍是 2xx**。

    Java 侧在 `AfterCommit` 里调它、失败只记日志，重试是唯一补救手段。
    把"已经没有可删的了"报成失败，会让每轮重试都失败一次、日志被噪声填满 ——
    真故障（连不上 kb-ai）反而看不见。
    """
    insert_chunk(db_path, "seg-a1", doc_id="9001")

    first = _purge(client, docIds=["9001"])
    second = _purge(client, docIds=["9001"])

    assert first.json() == {"deletedChunks": 1, "matchedDocs": 1}
    assert second.status_code == 200
    assert second.json() == {"deletedChunks": 0, "matchedDocs": 0}


def test_purge_unknown_kb_is_not_404(client):
    """整个库在 kb-ai 里没有切片（比如从没 ingest 成功过）也不是错误。"""
    response = _purge(client, kbId="999999")

    assert response.status_code == 200, response.text
    assert response.json() == {"deletedChunks": 0, "matchedDocs": 0}


def test_purge_empty_doc_ids_deletes_nothing(client, db_path):
    """★ `docIds: []` = 一行都不删。**不能**退化成"整库"。

    Java 侧若因为 bug 传了个空数组（比如过滤完发现没有可删的文档），
    这里若把"空"当成"没给"（= 整库），症状是"删一个文档，整个库都检索不到了"，
    而请求本身 200、完全合法 —— 这种事在日志里找不到任何异常。
    """
    insert_chunk(db_path, "seg-a1", doc_id="9001", kb_id="5001")
    insert_chunk(db_path, "seg-a2", doc_id="9002", kb_id="5001")

    response = _purge(client, docIds=[])

    assert response.status_code == 200, response.text
    assert response.json() == {"deletedChunks": 0, "matchedDocs": 0}
    assert db.count_document(db_path, "9001") == 1
    assert db.count_document(db_path, "9002") == 1


def test_purge_blank_doc_ids_deletes_nothing(client, db_path):
    """空白 doc_id 同样只落到"不匹配"，不该被当成"没给 docIds"。"""
    insert_chunk(db_path, "seg-a1", doc_id="9001")

    response = _purge(client, docIds=["", "  "])

    assert response.json() == {"deletedChunks": 0, "matchedDocs": 0}
    assert db.count_document(db_path, "9001") == 1


def test_purge_requires_kb_id(client):
    """kbId 缺失 → 400（契约校验），不是默认删点什么。"""
    response = client.post("/ai/purge", json={}, headers={"X-Internal-Token": _token()})

    assert response.status_code == 400, response.text
    assert response.json()["error"] == "invalid_request"


# ======================= 与检索/缓存的联动 =======================

def test_purged_document_is_no_longer_retrievable(client, db_path):
    """端到端：清完之后那次检索**召不回**了。

    只断言"库里的行数变 0"是不够的 —— 检索还有一层分词缓存与候选集构建，
    "行删了但仍从缓存里返回"这种事，只看行数是看不出来的。
    """
    insert_chunk(db_path, "seg-hr", kb_id="5001", content="员工每年享有五天年假，工作满三年后增加到十天。")

    def search():
        response = client.post(
            "/ai/retrieve",
            json={
                "question": "年假有几天",
                "deptIds": ["1001"],
                "kbIds": ["5001"],
                "topK": 5,
                "retrievalMode": "bm25",
            },
        )
        assert response.status_code == 200, response.text
        return [segment["segmentId"] for segment in response.json()["segments"]]

    assert search() == ["seg-hr"]
    cache_after_search = bm25.cache_size()
    assert cache_after_search > 0, "检索没走到分词缓存，这条用例的前提不成立"

    _purge(client)

    assert search() == [], "切片删了却还能召回到 —— 删除没有真的落到检索路径上"
    # 清完顺手丢掉这些切片的分词缓存，否则同 doc+version 重新 ingest 后
    # 内容变了还会用上旧分词（bm25 的 docstring 里写了这个前提）。
    assert bm25.cache_size() < cache_after_search, "分词缓存没被丢弃"
