"""流式回答未正常完成时，保留此前正文但不能宣告成功。"""
import json

import pytest

from app.chat.pipeline import stream_events
from app.errors import ApiError
from app.llm.credentials import LlmCredential
from app.llm.openai_compat import OpenAiCompatLlmProvider
from app.retrieval import SearchResult
from app.schemas import Segment


def frame(text=None, reason=None):
    choice = {"delta": {"content": text} if text is not None else {}}
    if reason is not None:
        choice["finish_reason"] = reason
    return ("data: " + json.dumps({"choices": [choice]}, ensure_ascii=False) + "\n\n").encode("utf-8")


def provider(stub):
    return OpenAiCompatLlmProvider(LlmCredential(base_url=stub.base_url, model="test-model"))


@pytest.mark.parametrize("reason,error", [
    (None, "llm_stream_incomplete"),
    ("length", "llm_answer_truncated"),
    ("content_filter", "llm_output_blocked"),
    ("tool_calls", "llm_unsupported_finish_reason"),
    ("function_call", "llm_unsupported_finish_reason"),
])
def test_incomplete_response_keeps_partial_text_and_reports_error(llm_stub, reason, error):
    wire = [frame("域账号密码每90")]
    if reason is not None:
        wire += [frame(reason=reason), b"data: [DONE]\n\n"]
    llm_stub.reset(wire=wire)
    answer = []
    with pytest.raises(ApiError) as info:
        for text in provider(llm_stub).stream_answer(question="q", segments=[], history=[]):
            answer.append(text)
    assert answer == ["域账号密码每90"]
    assert info.value.status_code == 502
    assert info.value.error == error
    assert len(llm_stub.seen) == 1, "A partially emitted answer must not be retried"


@pytest.mark.parametrize("tail", [
    [b"data: [DONE]\n\n"],
    [frame(reason="stop")],
    [frame(reason="stop"), b'data: {"choices":[],"usage":{"total_tokens":10}}\n\n', b"data: [DONE]\n\n"],
])
def test_explicit_completion_accepts_compatible_provider_shapes(llm_stub, tail):
    llm_stub.reset(wire=[frame("完整回答。"), *tail])
    assert list(provider(llm_stub).stream_answer(question="q", segments=[], history=[])) == ["完整回答。"]


def test_pipeline_never_emits_done_after_truncation(llm_stub):
    llm_stub.reset(wire=[frame("密码每90"), frame(reason="length"), b"data: [DONE]\n\n"])
    events = list(stream_events(
        question="密码多久换一次", search_result=SearchResult(segments=[Segment(
            segmentId="source-1", docId="source", content="密码每90天更换一次。",
        )]), history=[], provider=provider(llm_stub), session_id=None,
        message_id="1", trace_id="stream-regression",
    ))
    assert [payload["text"] for name, payload in events if name == "delta"] == ["密码每90"]
    assert events[-1][0] == "error"
    assert events[-1][1]["code"] == 40002
    assert "done" not in [name for name, _ in events]
    assert "citation" not in [name for name, _ in events]


def test_normal_stop_can_include_the_final_text(llm_stub):
    llm_stub.reset(wire=[frame("完整回答。", reason="stop")])
    assert list(provider(llm_stub).stream_answer(question="q", segments=[], history=[])) == ["完整回答。"]


def test_blocked_terminal_frame_does_not_emit_new_content(llm_stub):
    llm_stub.reset(wire=[frame("此前内容"), frame("不应新增的内容", reason="content_filter")])
    chunks = []
    with pytest.raises(ApiError, match="内容审核"):
        for text in provider(llm_stub).stream_answer(question="q", segments=[], history=[]):
            chunks.append(text)
    assert chunks == ["此前内容"]
