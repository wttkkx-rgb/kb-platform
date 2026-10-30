"""回答引用格式错误时保留正文，但不能发送成功完成事件。"""
import pytest

from app.chat.pipeline import stream_events
from app.retrieval import SearchResult
from app.schemas import Segment


SEGMENTS = [Segment(segmentId="doc-1-0", docId="doc", content="L3数据禁止存入个人网盘。")]


def answer_events(answer):
    class Provider:
        configured = True
        name = "test-only"
        calls = 0

        def stream_answer(self, **kwargs):
            self.calls += 1
            yield answer

    provider = Provider()
    events = list(stream_events(question="数据应如何存放？", search_result=SearchResult(segments=SEGMENTS),
                              history=[], provider=provider, session_id=None, message_id="1", trace_id="citation-test"))
    assert provider.calls == 1
    return events


@pytest.mark.parametrize("answer", [
    "L3数据禁止存入个人网盘。[n]",
    "L3数据禁止存入个人网盘。[ N ]",
    "L3数据禁止存入个人网盘。",
    "L3数据禁止存入个人网盘。[0]",
    "L3数据禁止存入个人网盘。[9999]",
    "L3数据禁止存入个人网盘。[1][9]",
    "未找到相关依据[n]",
    pytest.param("回答[" + "9" * 5000 + "]", id="oversized-index"),
    "L3数据禁止存入个人网盘。[1][９]",
    "L3数据禁止存入个人网盘。[1][٠]",
])
def test_invalid_citations_cannot_finish_successfully(answer):
    events = answer_events(answer)
    assert [v["text"] for k, v in events if k == "delta"] == [answer]
    assert events[-1][0] == "error"
    assert events[-1][1]["code"] == 40002
    assert "done" not in [k for k, _ in events]


def test_real_citation_and_data_level_marker_remain_valid():
    events = answer_events("[L3] 数据禁止存入个人网盘。[1]")
    assert events[-1][0] == "done"
    assert events[-1][1]["rejected"] is False
    citations = next(v["citations"] for k, v in events if k == "citation")
    assert [c["segmentId"] for c in citations] == ["doc-1-0"]


def test_legitimate_refusal_does_not_require_a_citation():
    events = answer_events("未找到相关依据")
    assert events[-1][0] == "done"
    assert events[-1][1]["rejected"] is True
    assert events[-1][1]["code"] == 40003


def test_supported_unicode_number_matches_existing_citation_parser():
    events = answer_events("L3数据禁止存入个人网盘。[１][١]")
    assert events[-1][0] == "done"
    citations = next(v["citations"] for k, v in events if k == "citation")
    assert [c["index"] for c in citations] == [1]
