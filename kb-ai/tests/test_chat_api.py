"""`/ai/chat` 接口的单测。

【本文件的断言针对"事件序列"，不是"HTTP 200"】
SSE 接口最没用的断言就是 `assert resp.status_code == 200` —— 它在一个
"流里什么都没发"的实现上照样绿。所以每个用例都把整条流用客户端解析器
还原成事件列表，再断言**事件名序列 + 关键 payload**。

【两个能力边界在这里被钉住】
1. **拒答路径完全不需要模型**：没召回到东西 → 200 + `done.rejected=true` + `code=40003`。
   这条路径在没接模型的当下也能真跑通，所以它是本轮能验收的部分。
2. **生成路径需要模型**：有召回、要生成 → 无 LLM 时 **503**（不是"流里发个 error"）。
   证据就是同一个问题、换一个看不见的部门，状态码从 503 变成 200 ——
   这个反差同时证明了**权限过滤在 chat 路径上真的生效了**。
"""

from __future__ import annotations

import pytest
from tests.conftest import insert_chunk
from tests.sse_parse import event_names, parse_sse

from app import tracing
from app.chat import NO_CONTEXT_CODE, NO_CONTEXT_TEXT
from app.errors import ApiError
from app.llm.credentials import (
    API_KEY_HEADER,
    BASE_URL_HEADER,
    MODEL_HEADER,
    LlmCredential,
    SOURCE_REQUEST_HEADER,
)

_ENDPOINT = "/ai/chat"


def _payload(**over) -> dict:
    # retrievalMode 必须显式给 bm25：默认是 hybrid，而未配 embedding 时 hybrid 会 503
    # （与 /ai/retrieve 同一个默认值，不制造第二套）。这条在 README 里也写了。
    body = {
        "question": "年假怎么算",
        "deptIds": ["1001"],
        "kbIds": ["5001"],
        "retrievalMode": "bm25",
    }
    body.update(over)
    return body


def _events(resp):
    return parse_sse(resp.text)


def _payload_of(resp, name: str):
    for event_name, payload in _events(resp):
        if event_name == name:
            return payload
    raise AssertionError(f"流里没有 {name} 事件，实际是 {event_names(resp.text)}")


def _retrieved(resp) -> list[dict]:
    return _payload_of(resp, "retrieval")["segments"]


class _StubProvider:
    """测试专用的假模型。

    **它只存在于测试里** —— 生产代码中没有任何假实现，这正是
    `app/llm/base.py` 那条红线的意思（假答案比假向量更糟）。
    它同时当探针用：把 `stream_answer` 收到的参数记下来，
    这样"history 有没有传下去""traceId 有没有被绑定"这类**机制**才有断言可写。
    """

    name = "stub"

    def __init__(self, chunks=None, raises=None):
        self._chunks = list(chunks or [])
        self._raises = raises
        self.seen: dict = {}

    @property
    def configured(self) -> bool:
        return True

    def stream_answer(self, *, question, segments, history, temperature=None):
        # 这一步在"流已经开始"之后执行 —— traceId 能被读到，就说明
        # `_sse_stream` 确实在流内重新绑定过（见 test_trace_id_is_bound_inside_the_stream）。
        self.seen.update(
            question=question,
            segments=list(segments),
            history=list(history),
            temperature=temperature,
            trace_id=tracing.current(),
        )
        # 先吐完 chunks **再**抛 —— "生成中途失败"这个场景的关键就是
        # "已经输出了一部分、然后断了"。一上来就抛的话，测到的是另一种情况
        # （这也是我第一版写错的地方：断言"已输出内容要留着"，结果一个 delta 都没有）。
        yield from self._chunks
        if self._raises is not None:
            raise self._raises


@pytest.fixture
def stub_llm(client):
    """把 LLM 装配换成桩。用真正的依赖注入点（`get_llm_binding`）而不是 monkeypatch 私有函数 ——
    前者顺便证明了那个接缝是可用的（它将来要被别的 provider 用）。"""
    from app.api.chat import LlmBinding, get_llm_binding
    from app.main import app

    def install(provider):
        app.dependency_overrides[get_llm_binding] = lambda: LlmBinding(
            provider=provider,
            credential=LlmCredential(
                api_key="sk-stub-0000", base_url="http://stub", model="stub", source="test"
            ),
        )
        return provider

    yield install
    app.dependency_overrides.pop(get_llm_binding, None)


# ============================================================ 拒答路径（不需要模型）

def test_no_context_returns_a_real_reject_stream(client):
    """没召回 → 一条完整的、真的拒答流。"""
    resp = client.post(_ENDPOINT, json=_payload())
    assert resp.status_code == 200
    assert event_names(resp.text) == [
        "start", "stage", "retrieval", "stage", "delta", "done",
    ]
    assert _retrieved(resp) == []
    assert _payload_of(resp, "delta")["text"] == NO_CONTEXT_TEXT

    done = _payload_of(resp, "done")
    assert done["rejected"] is True
    assert done["reason"] == "no_context"
    # `code` 是 Java 统计看板算"拒答率"的依据（§3.3.6 的 rejectRate 就是拿它算的），
    # 所以这个数字错了不会报错，只会让那个指标悄悄变成 0。
    assert done["code"] == NO_CONTEXT_CODE == 40003


def test_reject_stream_has_no_citation_event(client):
    """引用是"答案引用了哪几条"，没有答案就没有引用 ——
    真发一个空 citations 出来，前端得为它写特判。"""
    assert "citation" not in event_names(client.post(_ENDPOINT, json=_payload()).text)


def test_empty_kb_ids_is_fail_closed_not_all_kbs(client, db_path):
    """空 kbIds 走拒答，**不是**"不过滤"。

    若被解读成不过滤，这里会召回到 seg-1 → 变 503（有依据要生成）；
    所以"是 200 且检索为空"本身就是 fail-closed 生效的证据。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算")
    resp = client.post(_ENDPOINT, json=_payload(kbIds=[]))
    assert resp.status_code == 200
    assert _retrieved(resp) == []
    assert _payload_of(resp, "done")["rejected"] is True


# ============================================================ 权限过滤

def test_permission_filter_applies_inside_chat(client, db_path):
    """权限过滤在 chat 路径上同样生效 —— 用"503 vs 200"这个反差来证。

    看得见的部门 → 召回到 → 要生成 → 无 LLM → 503；
    看不见的部门 → 候选集空 → 拒答 → 200。
    两条都断言，缺一条这个测试就变成"只证明了能拒答"。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算")

    visible = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    assert visible.status_code == 503, "看得见的部门应当召回到内容，从而卡在'没有模型'这一步"

    invisible = client.post(_ENDPOINT, json=_payload(deptIds=["1002"]))
    assert invisible.status_code == 200
    assert _retrieved(invisible) == []
    assert _payload_of(invisible, "done")["rejected"] is True


def test_kb_filter_applies_inside_chat(client, db_path):
    """同理，换 kbIds 也该查不到。"""
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算")
    resp = client.post(_ENDPOINT, json=_payload(kbIds=["5099"]))
    assert resp.status_code == 200
    assert _retrieved(resp) == []


def test_retrieval_event_projects_only_contract_fields(client, db_path, stub_llm):
    """`retrieval` 事件里**不能带 content**（§3.6.5 给的结构没有它）。

    带了的话，每次问答都会把每段切片正文塞进流里；而且会把"检索命中什么"
    和"答案依据什么"混成一件 —— 前端看到的永远是切片全文而不是被引用的那一小段。

    （这条用例第一版忘了挂桩模型：有召回、又没模型时接口直接 503，
    根本没有流可断言，于是报"流里没有 retrieval 事件、实际是 []"。
    这个失败提醒了一件事 —— **断言"某事件不存在"之前，先确认流本身存在**。）
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算")
    stub_llm(_StubProvider(chunks=["好。"]))
    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    item = _retrieved(resp)[0]
    assert set(item) == {"segmentId", "docId", "docTitle", "headingPath", "pageNo", "score"}
    assert "content" not in item


# ============================================================ 无模型 → 503

def test_generate_path_is_503_without_llm(client, db_path):
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算")
    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    assert resp.status_code == 503
    body = resp.json()
    assert body["error"] == "llm_not_configured"
    # 报错要说清"该配哪一项"，否则看到 503 的人第一反应是去翻 Java 代码
    assert API_KEY_HEADER in body["message"]
    assert "KB_AI_LLM_PROVIDER" in body["message"]


def test_503_message_distinguishes_incomplete_headers_from_missing_configuration(client, db_path):
    """请求头**带了一部分**时，报错要说"凭据不完整"，而不是"本服务没接模型"。

    这两种情况的排查方向完全不同（一个是 Java 漏传 / 用户只填了半份配置，
    一个是部署没配），混成一句话的后果是：Java 明明把 Key 传下来了，
    看 503 的人还在查"是不是没配 Key"。

    ★ 本用例在 2026-10-17 接上真实现后改过口径：原先它发的是**三个头都齐**的请求，
      断言"已收到可用配置，但缺实现类"—— 现在实现类有了，那种请求会**真的去调上游**
      （见 `tests/test_llm_openai.py::test_chat_generates_a_real_answer_from_per_user_credentials`），
      所以"不完整"才是这条 503 路径现在唯一可能的情形。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算")
    resp = client.post(
        _ENDPOINT,
        json=_payload(deptIds=["1001"]),
        headers={
            # 只有 Key，没有 base_url / model —— 正是"Java 漏传了两个头"的形状
            API_KEY_HEADER: "sk-real-machine-key-3f2a",
        },
    )
    assert resp.status_code == 503
    message = resp.json()["message"]
    assert "不完整" in message
    assert f"source={SOURCE_REQUEST_HEADER}" in message
    # 而且**不能出现明文 Key**
    assert "sk-real-machine-key-3f2a" not in message
    assert "sk-…3f2a" not in message, "平台共享密钥的打码提示也只向管理员回显"


# ============================================================ 生成路径（桩模型）

def test_generate_path_emits_deltas_then_citations_then_done(client, db_path, stub_llm):
    insert_chunk(
        db_path, "seg-1", kb_id="5001", dept_id="1001",
        content="年假按工龄计算：1-10 年 5 天。", doc_id="doc-1",
    )
    stub_llm(_StubProvider(chunks=["年假按", "工龄计算[1]。"]))

    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"], messageId="1848100000000000009"))
    assert resp.status_code == 200
    assert event_names(resp.text) == [
        "start", "stage", "retrieval", "stage", "delta", "delta", "citation", "done",
    ]
    # 引用**必须在 delta 之后**（§3.6.5：编号要等生成完才确定）
    assert event_names(resp.text).index("citation") > event_names(resp.text).index("delta")

    citations = _payload_of(resp, "citation")["citations"]
    assert [c["index"] for c in citations] == [1]
    assert citations[0]["segmentId"] == "seg-1"
    assert citations[0]["docId"] == "doc-1"
    assert citations[0]["snippet"].startswith("年假按工龄计算")

    done = _payload_of(resp, "done")
    assert done["rejected"] is False
    assert done["finishReason"] == "stop"
    assert done["messageId"] == "1848100000000000009"


_TABLE_CONTENT = (
    "年假天数按**累计工龄**计算：\n"
    "| 累计工龄 | 年假天数 |\n"
    "|---|---|\n"
    "| 满 1 年不满 3 年 | 5 天 |\n"
    "| 满 3 年不满 5 年 | 7 天 |\n"
    "| 满 5 年及以上 | 10 天 |\n"
)


def test_table_answer_that_only_says_by_seniority_is_completed_from_the_cited_segment(client, db_path, stub_llm):
    """★ 3B 模型会把 5/7/10 的表格折叠成"按累计工龄计算"一句。

    2026-10-26 真机：检索命中了完整表格，答案却只有一个概括 —— 用户看不到天数。
    兜底只从**已被引用的片段**取表格行，并在问题问数量时触发；这是原文补全，
    不是让模型再编一遍。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001",
                 content=_TABLE_CONTENT, doc_id="doc-1")
    stub_llm(_StubProvider(chunks=["公司员工年假天数按累计工龄计算[1]。"]))

    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"], question="公司的年假有多少天？"))
    events = _events(resp)
    answer = "".join(payload["text"] for name, payload in events if name == "delta")

    assert "依据 [1] 原文" in answer
    assert "满 1 年不满 3 年：5 天" in answer
    assert "满 3 年不满 5 年：7 天" in answer
    assert "满 5 年及以上：10 天" in answer
    assert event_names(resp.text).count("delta") == 2, "补全必须作为额外的 delta 发出，前端才看得到"
    assert [c["index"] for c in _payload_of(resp, "citation")["citations"]] == [1]


def test_complete_table_answer_is_not_duplicated(client, db_path, stub_llm):
    """答案已经带了具体天数时不再补 —— 否则一段回答里会出现两遍同样的表格。"""
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001",
                 content=_TABLE_CONTENT, doc_id="doc-1")
    stub_llm(_StubProvider(chunks=["满 1 年不满 3 年 5 天，满 3 年不满 5 年 7 天，满 5 年及以上 10 天[1]。"]))

    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"], question="公司的年假有多少天？"))
    answer = "".join(payload["text"] for name, payload in _events(resp) if name == "delta")
    assert "依据 [1] 原文" not in answer
    assert event_names(resp.text).count("delta") == 1


def test_citation_lists_only_the_segments_the_answer_references(client, db_path, stub_llm):
    """全列出来会让"答案到底依据了哪一条"消失 —— 而引用列表的用途正是让人去核对。

    **索引对的是 `retrieval` 事件里的顺序**（1-based），所以这里拿事件里的
    第二个 segmentId 去比，而不是硬编码 `seg-2`：两段的 BM25 分数很接近，
    硬编码等于把断言绑在打分细节上，改一下分词就会红错地方。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001",
                 content="年假按工龄计算。", doc_id="doc-1", chunk_index=0)
    insert_chunk(db_path, "seg-2", kb_id="5001", dept_id="1001",
                 content="年假申请书要提前三天提交。", doc_id="doc-2", chunk_index=0)
    stub_llm(_StubProvider(chunks=["按制度[2]办理。"]))

    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    segments = _retrieved(resp)
    assert len(segments) == 2, "两段都该被召回 —— 只召回一段的话这条就测不到'只列被引用的那条'"

    citations = _payload_of(resp, "citation")["citations"]
    assert [c["index"] for c in citations] == [2]
    assert citations[0]["segmentId"] == segments[1]["segmentId"]
    assert segments[0]["segmentId"] not in [c["segmentId"] for c in citations]


def test_model_saying_no_context_is_recorded_as_a_rejection(client, db_path, stub_llm):
    """★ 召回到了东西、模型却说答不了 → 也要 `rejected=true` + `40003`。

    这是真机上暴露出来的：问「公司的股票代码是多少」，召回 4 段（其中一段分数 1.0，
    内容是别的主题），模型答「未找到相关依据」，而 `done.rejected` 是 false。
    用户看到的文案是对的 —— 所以这个错**在界面上看不出来**，只有统计看板知道：
    拒答率恒为 0，而拒答率是 §6 的验收指标之一。

    改坏方式：把 `_is_semantic_rejection` 的调用去掉，本断言变红。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算。")
    stub_llm(_StubProvider(chunks=["未找到", "相关依据"]))

    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    done = _payload_of(resp, "done")
    assert done["rejected"] is True
    assert done["code"] == 40003
    assert done["reason"] == "no_context"
    # 正文照发：前端拿到的就是那句「未找到相关依据」，不需要为拒答做特判。
    # 这里断言两段 delta 都到了，而不是断言整句 —— 模型是分两段吐的，
    # 原始 SSE 字节里不存在拼好的整句（断言整句会红在这条"分段"细节上，与拒答无关）。
    assert event_names(resp.text).count("delta") == 2
    assert "未找到" in resp.text and "相关依据" in resp.text
    assert _payload_of(resp, "citation")["citations"] == []


def test_answer_that_mentions_no_context_but_cites_a_segment_is_not_a_rejection(client, db_path, stub_llm):
    """「资料里没写股票代码，未找到相关依据，但第 1 条提到了融资」这种回答是有价值的。

    它确实出现了那八个字，但它**引用了片段** —— 判成拒答就把一次可用回答记成了
    「没答上来」，拒答率被虚报。所以条件是"没引用"与"那句话"同时成立。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="公司于 2020 年完成 A 轮融资。")
    stub_llm(_StubProvider(chunks=["资料里没有股票代码，未找到相关依据；但公司已于 2020 年完成 A 轮融资[1]。"]))

    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    done = _payload_of(resp, "done")
    assert done["rejected"] is False
    assert "code" not in done
    assert [c["index"] for c in _payload_of(resp, "citation")["citations"]] == [1]


def test_out_of_range_citation_marker_is_dropped(client, db_path, stub_llm):
    """不存在的引用不生成跳转，也不能把无法溯源的回答记成成功。"""
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算。")
    stub_llm(_StubProvider(chunks=["依据[9]是这样。"]))
    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    assert _payload_of(resp, "citation")["citations"] == []
    assert event_names(resp.text)[-1] == "error"
    assert "done" not in event_names(resp.text)


def test_provider_failure_after_deltas_emits_error_event(client, db_path, stub_llm):
    """生成中途失败：发 `error` 事件，**保留已输出内容**（§3.6.5）。"""
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算。")
    stub_llm(_StubProvider(chunks=["年假按"], raises=ApiError(504, "upstream_timeout", "超时了")))

    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    # 注意状态码：流已经开始，再想返 5xx 已经不可能 —— 这正是"能力检查必须在开流前"的原因
    assert resp.status_code == 200
    names = event_names(resp.text)
    assert names[-1] == "error"
    assert "delta" in names, "已输出的内容要留着"
    assert "done" not in names, "失败结束不该再发 done（前端无法区分两者）"
    assert _payload_of(resp, "error") == {"code": 40001, "message": "超时了"}


def test_unexpected_provider_failure_maps_to_40002(client, db_path, stub_llm):
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算。")
    stub_llm(_StubProvider(raises=RuntimeError("boom")))
    resp = client.post(_ENDPOINT, json=_payload(deptIds=["1001"]))
    error = _payload_of(resp, "error")
    assert error["code"] == 40002
    # 不把异常原文吐给前端（§4.4），但要有话说
    assert "boom" not in error["message"]
    assert error["message"]


# ============================================================ 契约细节

def test_history_and_temperature_reach_the_provider(client, db_path, stub_llm):
    """多轮追问（"那它呢？"）全靠 history 传下来，丢了不会报错、只会答非所问。"""
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算。")
    stub = stub_llm(_StubProvider(chunks=["好。"]))
    client.post(
        _ENDPOINT,
        json=_payload(
            deptIds=["1001"],
            history=[{"role": "user", "content": "年假几天"}, {"role": "assistant", "content": "5 天"}],
            temperature=0.7,
        ),
    )
    # `history` 传下去的是 pydantic 对象（不是 dict）—— 所以别拿下标取字段
    assert [item.content for item in stub.seen["history"]] == ["年假几天", "5 天"]
    assert stub.seen["temperature"] == 0.7
    assert stub.seen["segments"], "召回片段要传给模型，否则生成就没有依据"


def test_start_event_carries_session_and_trace(client):
    resp = client.post(_ENDPOINT, json=_payload(sessionId="s-123"), headers={"X-Trace-Id": "abc123"})
    start = _payload_of(resp, "start")
    assert start["sessionId"] == "s-123"
    assert start["traceId"] == "abc123"


def test_trace_id_is_bound_inside_the_stream(client, db_path, stub_llm):
    """**机制断言**：流内（模型被调用的那一刻）traceId 必须还在。

    为什么必须单独钉这条：`_sse_stream` 是在路由函数返回**之后**才被消费的，
    而中间件的 `finally: unbind` 在响应头就绪时已经跑完了。不自己重绑的话，
    流式生成这一大段的日志前缀全是 `[-]` —— 排查"某次问答为什么慢"时，
    能定位的只有检索那一段，**最慢的那一段反而没有身份**（LESSONS 76 是同一个坑）。

    桩 provider 在 `stream_answer` 里读 `tracing.current()`，所以它读到的值
    就是"生成阶段日志会带上的值"。
    """
    insert_chunk(db_path, "seg-1", kb_id="5001", dept_id="1001", content="年假按工龄计算。")
    stub = stub_llm(_StubProvider(chunks=["年假按", "工龄计算[1]。"]))
    client.post(_ENDPOINT, json=_payload(deptIds=["1001"]), headers={"X-Trace-Id": "trace-in-stream"})
    assert stub.seen.get("trace_id") == "trace-in-stream"


def test_message_id_is_generated_as_decimal_when_java_forgot(client):
    """Java 没传时 kb-ai 兜一个 19 位十进制（形状上能进 BIGINT 列）。

    这条同时是"契约缺一条通道"的证据：§3.6.5 要 `start.messageId`，
    §4.3 没有让它下来的字段（待定项 ⑭）。
    """
    start = _payload_of(client.post(_ENDPOINT, json=_payload()), "start")
    assert start["messageId"].isdigit()
    assert len(start["messageId"]) == 19


def test_sse_headers_are_on_the_response(client):
    resp = client.post(_ENDPOINT, json=_payload())
    assert resp.headers["content-type"].startswith("text/event-stream")
    assert resp.headers["x-accel-buffering"] == "no"


def test_empty_question_is_400(client):
    resp = client.post(_ENDPOINT, json=_payload(question=""))
    assert resp.status_code == 400
    assert resp.json()["error"] == "invalid_request"


def test_missing_dept_ids_is_400(client):
    """权限过滤依赖它 —— 空了就不能"至少试试不过滤"。"""
    body = _payload()
    del body["deptIds"]
    resp = client.post(_ENDPOINT, json=body)
    assert resp.status_code == 400
