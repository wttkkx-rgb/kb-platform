"""代码中的下标和占位符是正文，不应被当作模型引用。"""
import pytest

from app.chat.pipeline import _citation_error, _citations
from app.schemas import Segment

SEGMENTS = [Segment(segmentId="doc-1", docId="doc", content="代码示例")]


@pytest.mark.parametrize("code", [
    "`arr[0]`", "`[n]`", "`` `arr[99]` ``",
    "```python\narr[0]\n[n]\n```", "~~~python\narr[9999]\n~~~",
    "```text\narr[0]\n``\n[n]\n```",
])
def test_code_literals_do_not_invalidate_real_citations(code):
    text = f"例子：\n{code}\n来源[1]。"
    citations = _citations(text, SEGMENTS)
    assert [c["index"] for c in citations] == [1]
    assert _citation_error(text, citations, len(SEGMENTS)) is None


def test_code_citation_does_not_count_as_evidence():
    text = "```text\n仅有代码中的[1]\n```"
    assert _citations(text, SEGMENTS) == []
    assert _citation_error(text, [], 1) is not None


def test_invalid_real_citation_after_code_is_still_rejected():
    text = "`arr[0]`来源[1][9]。"
    assert _citation_error(text, _citations(text, SEGMENTS), 1) is not None


def test_unclosed_fence_masks_the_remainder():
    text = "来源[1]。\n```text\narr[0]\n[n]"
    citations = _citations(text, SEGMENTS)
    assert [c["index"] for c in citations] == [1]
    assert _citation_error(text, citations, 1) is None


def test_unmatched_inline_tick_does_not_hide_real_invalid_citation():
    text = "反引号未闭合`来源[9]"
    assert _citation_error(text, _citations(text, SEGMENTS), 1) is not None


@pytest.mark.parametrize("text", [
    r"来源[1]，转义反引号\`正文引用[9]\`。",
    "来源[1]，未闭合`\n\n另一段的引用[9]`。",
    "来源[1]，未闭合`\n# 标题中的引用[9]`。",
    "来源[1]，未闭合`\n> 引用块中的引用[9]`。",
    "来源[1]，未闭合`\n- 列表中的引用[9]`。",
])
def test_escaped_or_cross_paragraph_ticks_do_not_hide_invalid_citations(text):
    assert _citation_error(text, _citations(text, SEGMENTS), 1) is not None


def test_backslash_inside_inline_code_does_not_escape_its_closing_tick():
    text = r"代码`arr[0]\`，来源[1]。"
    assert _citation_error(text, _citations(text, SEGMENTS), 1) is None


def test_indented_code_is_not_treated_as_a_real_citation():
    text = "来源[1]。\n\n    arr[0]\n    [n]"
    assert _citation_error(text, _citations(text, SEGMENTS), 1) is None
