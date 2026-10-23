"""`POST /ai/retrieve` 的契约与行为（走真 HTTP，用 TestClient）。

这里有两条断言是"整个权限模型"的支点：
  - `test_dept_filter_hides_other_department`（别的部门的切片查不出来）
  - `test_empty_kb_ids_is_fail_closed`（可见库为空 → 空结果，而不是"不限库"）
只验"能查到"的话，"过滤被整个去掉"时测试照样全绿。
"""

from __future__ import annotations

import pytest

from tests.conftest import insert_chunk


def _retrieve(client, **overrides):
    payload = {
        "question": "年假有几天",
        "deptIds": ["1001"],
        "kbIds": ["5001"],
        "topK": 5,
        "retrievalMode": "bm25",
    }
    payload.update(overrides)
    return client.post("/ai/retrieve", json=payload)


def test_bm25_recalls_the_relevant_chunk(client, db_path):
    insert_chunk(db_path, "seg-hr", content="员工每年享有五天年假，工作满三年后增加到十天。")
    insert_chunk(db_path, "seg-fin", content="报销流程：登录系统后提交发票照片，财务在三个工作日内审批。")

    response = _retrieve(client)
    assert response.status_code == 200, response.text
    body = response.json()

    assert [segment["segmentId"] for segment in body["segments"]] == ["seg-hr"]
    segment = body["segments"][0]
    assert segment["docId"] == "doc-seg-hr"
    assert "年假" in segment["content"]
    # bm25Score 给的是原始分（排查用），score 是归一化后的总分（0~1，可跨查询比较）
    assert segment["bm25Score"] > 0
    assert 0.0 <= segment["score"] <= 1.0
    # 本轮没有向量通道与精排，这两项必须是 null（**不是 0**）——
    # 0 会被读成"算过、结果是 0 分"，而事实是"没算"。
    assert segment["vectorScore"] is None
    assert segment["rerankScore"] is None
    assert isinstance(body["costMs"], int)


def test_dept_filter_hides_other_department(client, db_path):
    """★ 反向验证：同一句问题，换个部门必须查不到。

    正向断言（"能查到"）在过滤被去掉时**照样会绿** —— 只有这条能钉住过滤真的存在。
    """
    insert_chunk(db_path, "seg-hr-1001", dept_id="1001", content="员工每年享有五天年假。")
    insert_chunk(db_path, "seg-hr-1002", dept_id="1002", content="员工每年享有五天年假。")

    visible = _retrieve(client, deptIds=["1001"])
    assert [segment["segmentId"] for segment in visible.json()["segments"]] == ["seg-hr-1001"]

    hidden = _retrieve(client, deptIds=["1002"])
    assert [segment["segmentId"] for segment in hidden.json()["segments"]] == ["seg-hr-1002"]

    # 而且 1001 拿不到 1002 的那份（两个方向的过滤都要成立）
    assert "seg-hr-1002" not in [segment["segmentId"] for segment in visible.json()["segments"]]


def test_kb_filter_limits_scope(client, db_path):
    insert_chunk(db_path, "seg-kb1", kb_id="5001", content="年假有五天。")
    insert_chunk(db_path, "seg-kb2", kb_id="5002", content="年假有五天。")

    body = _retrieve(client, kbIds=["5002"]).json()
    assert [segment["segmentId"] for segment in body["segments"]] == ["seg-kb2"]


def test_empty_kb_ids_is_fail_closed(client, db_path):
    """可见库为空 → **空结果**，不是"不限库"。

    "空集合"是本次会话里反复出现的一个判断点（Java 侧同样短路）。把它当成
    "没有过滤条件"会导致全库检索 —— 而那是权限事故，不是查询问题。
    这里断言的是"返回 200 + 空列表"，与"服务出错"区分开。

    **这条是契约级断言，不是机制级断言**：它保证对外行为，但证明不了是哪一层
    给的（fail-closed 有 api 短路 + 存储层特判两层）。实测变异 M9/M10/M11
    （分别删一层、一起删）它都不红 —— 因为 SQLite 对 `IN ()` 宽容、自己就返回 0 行。
    机制由这两条各自钉住：
      - `test_empty_kb_ids_does_not_even_touch_the_store`（api 层）
      - `test_store.py::test_visible_rows_does_not_query_when_scope_is_empty`（存储层）
    """
    insert_chunk(db_path, "seg-1", content="年假有五天。")
    response = _retrieve(client, kbIds=[])
    assert response.status_code == 200
    assert response.json()["segments"] == []


def test_empty_kb_ids_does_not_even_touch_the_store(client, monkeypatch):
    """★ 空 kbIds → **api 层短路，根本不碰存储层**（这一层独有的可观测）。

    【为什么不能只断言"200 + 空列表"】下面 `test_empty_kb_ids_is_fail_closed`
    只断言结果，而结果在 SQLite 上是拦不住的：它容忍 `IN ()`（返回 0 行），
    所以就算把 api 层短路和存储层特判**都删掉**，端到端照样是 200 + 空列表。
    变异验证给的结论很硬：M9/M10/M11 三个变异（分别删一层、一起删）
    **都没有任何用例变红** —— 除非断言到"机制"而不是"结果"。

    所以这里把存储层换成一个会炸的替身：短路还在 → 200；短路没了 → 500。
    """
    from app.store import db as db_module

    def explode(*args, **kwargs):
        raise AssertionError("空 kbIds 不该走到存储层")

    monkeypatch.setattr(db_module, "visible_rows", explode)

    response = _retrieve(client, kbIds=[])
    assert response.status_code == 200, response.text
    assert response.json()["segments"] == []


def test_no_hit_returns_empty_not_error(client, db_path):
    """问一句候选集里完全没有的事：200 + 空列表。

    `hit=false` 是**正常结果**（§3.7.2 的命中率就是拿它算的）。
    返回 404/500 会让 Python 侧的调用方把"没答上来"当成"服务坏了"。
    """
    insert_chunk(db_path, "seg-1", content="报销流程：提交发票照片。")
    response = _retrieve(client, question="宇宙飞船的推进剂配方是什么")
    assert response.status_code == 200
    assert response.json()["segments"] == []


def test_empty_store_returns_empty(client):
    response = _retrieve(client)
    assert response.status_code == 200
    assert response.json()["segments"] == []


def test_vector_mode_without_embedding_is_503(client, db_path):
    """没有 embedding 就明确报 503 —— **不降级成 bm25**。

    降级看起来"更友好"，但它让"我要的是向量检索，为什么结果这么差"
    变成一个查不出来的问题：调用方拿到 200，无从知道排序其实来自另一条通道。
    """
    from tests.conftest import insert_chunk as _insert

    _insert(db_path, "seg-1", content="年假有五天。")
    response = _retrieve(client, retrievalMode="vector")
    assert response.status_code == 503
    assert response.json()["error"] == "embedding_not_configured"


def test_explicit_hybrid_is_503_while_embedding_is_off(client, db_path):
    """**点名要** hybrid 但没有 embedding → 503，绝不降级成 bm25。

    "不降级"这条约束的边界在这里：调用方说了要什么，就必须给什么或者报错。
    悄悄用 bm25 顶替，会让"我要的是混合检索，为什么结果这么差"变成一个查不出来的问题。
    （不传模式 / `auto` 是另一回事，见下面两条 —— 那语义本来就是"你来挑"。）
    """
    insert_chunk(db_path, "seg-1", content="年假有五天。")
    response = _retrieve(client, retrievalMode="hybrid")
    assert response.status_code == 503
    assert response.json()["error"] == "embedding_not_configured"


def test_absent_mode_falls_back_to_bm25_while_embedding_is_off(client, db_path):
    """★ 待定项 ⑮ 的定案（方案 B）：不传模式 = 让本服务按能力挑。

    **这条测试在改动之前是反的** —— 那时不传模式写死落到 `hybrid`，于是没有 embedding
    时直接 503。而 Java 的问答在 `retrievalMode=auto` 时**正是"不下发这个字段"**，
    所以"经 Java 的问答"在本机必然 40002，连拒答流都产不出来。
    现在不传模式挑的是当前能力下唯一真能跑通的通道，并且**真的召回**（不只是不报错）。
    """
    insert_chunk(db_path, "seg-hr", content="员工每年享有五天年假，工作满三年后增加到十天。")

    response = client.post(
        "/ai/retrieve", json={"question": "年假有几天", "deptIds": ["1001"], "kbIds": ["5001"]}
    )
    assert response.status_code == 200, response.text
    # 召回结果必须与显式 bm25 一致 —— 否则"回落"只是不报错，通道未必真换了
    assert [s["segmentId"] for s in response.json()["segments"]] == ["seg-hr"]


def test_auto_is_resolved_here_and_says_so_in_the_log(client, db_path, caplog):
    """`auto` 是合法值，落到本服务按能力挑 —— **并且把"挑了哪条、为什么"记进日志**。

    `SearchResult.mode` 只回答"最后用了什么"（`mode=bm25`），答不了
    "我说的是 auto，怎么变 bm25 了"。这句话正是排查"换台机器结果不一样"时要问的。
    """
    insert_chunk(db_path, "seg-hr", content="员工每年享有五天年假。")

    with caplog.at_level("INFO", logger="app.retrieval"):
        response = _retrieve(client, retrievalMode="auto")

    assert response.status_code == 200, response.text
    assert [s["segmentId"] for s in response.json()["segments"]] == ["seg-hr"]
    assert "retrievalMode=auto 解析为 bm25" in caplog.text


def test_auto_picks_hybrid_once_embedding_exists(client, db_path, monkeypatch, caplog):
    """能力齐了之后，同一句 `auto` 会自动改走 hybrid —— **调用方一行都不用改**。

    【怎么断言"它真的去了 hybrid"】
    给 provider 配置成可用（configured=True），插入带向量的切片，那么 `auto`
    会解析成 `hybrid`（向量通道参与融合）。断言两点：
      1. 返回 200 且**真的召回**（不再停在"向量通道未实现"的 503）；
      2. 命中切片的 `vectorScore` 非空 —— 只有向量通道参与，这个字段才有值。
    配套地，**不**再是"vector_not_implemented"那条错误（那正是接上向量通道后该发生的变化）。
    """
    from app.store import vector as vector_store

    insert_chunk(db_path, "seg-hr", content="员工每年享有五天年假。",
                 vector=[1.0, 0.0, 0.0])

    class _Ready:
        name = "stub"
        configured = True

        def embed_query(self, text):
            return [1.0, 0.0, 0.0]

    monkeypatch.setattr("app.retrieval.build_provider", lambda _settings: _Ready())

    with caplog.at_level("INFO", logger="app.retrieval"):
        response = _retrieve(client, retrievalMode="auto")

    assert response.status_code == 200, response.text
    body = response.json()
    assert [s["segmentId"] for s in body["segments"]] == ["seg-hr"]
    # 走 hybrid 时向量通道参与了 → vectorScore 有值（不是 None）
    assert body["segments"][0]["vectorScore"] is not None
    # 走 hybrid 时不该打那条"解析为 bm25"的日志
    assert "解析为 bm25" not in caplog.text


def _patch_vector_provider(monkeypatch, query_vector):
    """注入一个配置好的 provider：`embed_query` 返回固定向量。"""

    class _Ready:
        name = "stub"
        configured = True

        def embed_query(self, text):
            return query_vector

    monkeypatch.setattr("app.retrieval.build_provider", lambda _settings: _Ready())
    return _Ready


def test_vector_mode_ranks_by_cosine(client, db_path, monkeypatch):
    """向量模式：只有向量通道，按余弦相似度排序，且 vectorScore 有值、bm25Score 为 null。"""
    insert_chunk(db_path, "seg-a", kb_id="5001", content="年假", vector=[1.0, 0.0, 0.0])   # cos 1.0
    insert_chunk(db_path, "seg-b", kb_id="5001", content="年假", vector=[0.8, 0.6, 0.0])   # cos 0.8

    _patch_vector_provider(monkeypatch, query_vector=[1.0, 0.0, 0.0])

    response = _retrieve(client, retrievalMode="vector", topK=10)
    assert response.status_code == 200, response.text
    body = response.json()
    assert [s["segmentId"] for s in body["segments"]] == ["seg-a", "seg-b"]
    first = body["segments"][0]
    assert first["vectorScore"] > 0
    assert first["bm25Score"] is None, "纯向量模式不该有 bm25 分"
    assert 0.0 <= first["score"] <= 1.0


def test_vector_mode_drops_orthogonal_chunks(client, db_path, monkeypatch):
    """sim <= 0 的切片不算命中（与 bm25 的"score > 0"同一条 hit 语义）。"""
    insert_chunk(db_path, "seg-orth", kb_id="5001", content="正交", vector=[0.0, 1.0, 0.0])
    _patch_vector_provider(monkeypatch, query_vector=[1.0, 0.0, 0.0])

    response = _retrieve(client, retrievalMode="vector", topK=10)
    assert response.status_code == 200
    assert response.json()["segments"] == []


def test_vector_score_is_absolute_cosine_not_minmax(client, db_path, monkeypatch):
    """★ 向量模式的 score 是**绝对**余弦相似度，不是 min-max 归一化。

    只有一个命中、余弦只有 0.3 时，score 应 ≈ 0.3；若有人把它改成 min-max，
    这唯一的 0.3 会被映射成 1.0 —— 跨查询可比性随即丢失
    （"这一批都不太像"被谎报成"很像"，§4.2 的 top_score 也就没意义了）。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", content="唯一的一条",
                 vector=[0.3, 0.9539392, 0.0])  # 归一化向量，与 query 的余弦正好 0.3
    _patch_vector_provider(monkeypatch, query_vector=[1.0, 0.0, 0.0])

    response = _retrieve(client, retrievalMode="vector", topK=10)
    body = response.json()
    assert len(body["segments"]) == 1
    assert body["segments"][0]["score"] == pytest.approx(0.3, abs=0.01)


def test_vector_mode_skips_chunks_without_vector(client, db_path, monkeypatch):
    """vector=NULL（embedding 未配置时期建的切片）不参与向量通道。"""
    insert_chunk(db_path, "seg-old", kb_id="5001", content="无向量")  # 不传 vector
    _patch_vector_provider(monkeypatch, query_vector=[1.0, 0.0, 0.0])

    response = _retrieve(client, retrievalMode="vector", topK=10)
    assert response.status_code == 200
    assert response.json()["segments"] == []


def test_hybrid_mode_merges_both_channels(client, db_path, monkeypatch):
    """hybrid 走 RRF 融合：bm25 与向量两条通道都参与，命中切片同时带 bm25Score 与 vectorScore。"""
    insert_chunk(db_path, "seg-1", kb_id="5001", content="员工每年享有五天年假。",
                 vector=[1.0, 0.0, 0.0])
    insert_chunk(db_path, "seg-2", kb_id="5001", content="报销发票流程说明。",
                 vector=[0.5, 0.5, 0.0])

    _patch_vector_provider(monkeypatch, query_vector=[1.0, 0.0, 0.0])

    response = _retrieve(client, retrievalMode="hybrid", topK=10)
    assert response.status_code == 200, response.text
    segments = response.json()["segments"]
    # 年假那条：bm25（"年假"命中）与向量（cos 1.0）都排前 → 融合后第一
    assert segments[0]["segmentId"] == "seg-1"
    assert segments[0]["vectorScore"] > 0
    assert segments[0]["bm25Score"] > 0


def test_unknown_mode_is_400(client):
    response = _retrieve(client, retrievalMode="fuzzy")
    assert response.status_code == 400
    assert "retrievalMode" in response.json()["message"]
    # 报错信息要把合法值列全 —— 少了 auto 会让人以为它不合法（上一轮的注释就这么写过）
    assert "auto" in response.json()["message"]


def test_empty_dept_ids_is_400(client):
    """deptIds 为空必须拒绝：它是权限过滤的唯一依据，空集合没有安全解释。"""
    response = _retrieve(client, deptIds=[])
    assert response.status_code == 400
    assert "deptIds" in response.json()["message"]


def test_whitespace_dept_ids_falls_through_to_our_own_check(client):
    """★ `deptIds=["  "]` 能过 pydantic 的 `min_length=1`，落到**我们自己的**校验里。

    两条路径都返回 400，但消息来源不同：空列表是 pydantic 给的英文结构化提示，
    而"全是空白字符串"（它骗过了长度校验）由 `retrieve()` 里的分支挡下。
    真机验收时只打了 `[]`，于是那条分支一次都没被走到 —— 这条把它钉住，
    免得日后有人看着"没被触发过"把它当死代码删掉。
    """
    response = _retrieve(client, deptIds=["   "])
    assert response.status_code == 400
    assert "deptIds" in response.json()["message"]


def test_blank_question_is_400(client):
    response = _retrieve(client, question="   ")
    assert response.status_code == 400


def test_trace_id_is_echoed(client):
    """traceId 要沿用上游给的值并回写响应头 —— 两侧日志靠它串起来。"""
    response = client.post(
        "/ai/retrieve",
        json={"question": "年假", "deptIds": ["1001"], "kbIds": ["5001"], "retrievalMode": "bm25"},
        headers={"X-Trace-Id": "abc-123_XYZ"},
    )
    assert response.headers["X-Trace-Id"] == "abc-123_XYZ"


def test_illegal_trace_id_is_replaced(client):
    """不合规的 traceId 不能原样进日志（可伪造日志行），要被换掉。"""
    response = client.post(
        "/ai/retrieve",
        json={"question": "年假", "deptIds": ["1001"], "kbIds": ["5001"], "retrievalMode": "bm25"},
        headers={"X-Trace-Id": "bad\r\ninjected"},
    )
    returned = response.headers["X-Trace-Id"]
    assert returned != "bad\r\ninjected"
    assert "\n" not in returned and len(returned) == 16
