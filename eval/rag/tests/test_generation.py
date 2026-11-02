import copy
import json
from pathlib import Path
import sys

import pytest

BASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BASE))
from generation_metrics import audit_citations
from run_generation import CallBudget, generate_case, load_snapshot, without_proxies
from run import evaluate


@pytest.fixture(scope="module")
def current_snapshot(tmp_path_factory):
    """单元测试使用当前代码生成的临时夹具，不依赖或改写历史成绩。"""
    path = tmp_path_factory.mktemp("generation-fixture") / "retrieval.json"
    path.write_text(json.dumps(evaluate(repeats=1), ensure_ascii=False), encoding="utf-8")
    return path


def test_audit_finds_markers_dropped_by_production_parser():
    hits = [{"doc_id": "a", "segment_id": "a-1", "content": "有据可查"}]
    result = audit_citations("答案[1]，错误[9]", [{"index": 1, "docId": "a", "segmentId": "a-1", "snippet": "有据可查"}], hits)
    assert result["invalid_markers"] == [9]
    assert result["invalid_entries"] == []
    assert result["valid_entry_count"] == 1


def test_audit_requires_citation_to_match_marker_and_source():
    hits = [{"doc_id": "a", "segment_id": "a-1", "content": "原文"}]
    result = audit_citations("答案[1]", [{"index": 1, "docId": "wrong", "segmentId": "a-1", "snippet": "原文"}], hits)
    assert result["invalid_entries"] == [1]
    assert result["valid_entry_count"] == 0


def test_budget_is_reserved_before_request_and_never_retries(tmp_path):
    budget = CallBudget(tmp_path / "attempts.jsonl", limit=1)
    budget.reserve("case-1")
    assert budget.count == 1
    with pytest.raises(ValueError):
        budget.reserve("case-1")
    with pytest.raises(ValueError):
        budget.reserve("case-2")
    assert len((tmp_path / "attempts.jsonl").read_text().splitlines()) == 1


def test_fixed_snapshot_matches_annotations_and_rejects_stale_hash(tmp_path, current_snapshot):
    baseline = load_snapshot(current_snapshot)
    assert len(baseline["cases"]) == 28
    import json
    altered = copy.deepcopy(baseline)
    altered["environment"]["cases_sha256"] = "stale"
    path = tmp_path / "stale.json"
    path.write_text(json.dumps(altered), encoding="utf-8")
    with pytest.raises(ValueError, match="hash"):
        load_snapshot(path)


class Stub:
    configured = True
    name = "test-only"

    def __init__(self, fail=False):
        self.calls = 0
        self.fail = fail

    def stream_answer(self, **kwargs):
        self.calls += 1
        if self.fail:
            raise RuntimeError("test upstream error")
        yield "7 天[1]"


def test_generation_uses_production_events_and_keeps_error(tmp_path, current_snapshot):
    case = load_snapshot(current_snapshot)["cases"][0]
    budget = CallBudget(tmp_path / "attempts.jsonl")
    stub = Stub()
    result = generate_case(case, stub, budget)
    assert result["answer"] == "7 天[1]"
    assert result["completed"] is True
    assert result["citations"][0]["segmentId"] == case["hits"][0]["segment_id"]
    assert budget.count == stub.calls == 1
    failing = Stub(fail=True)
    result = generate_case({**case, "id": "failed-case"}, failing, budget)
    assert result["completed"] is False
    assert result["errors"]
    assert result["rejected"] is None
    assert budget.count == 2 and failing.calls == 1


def test_empty_context_is_application_refusal_without_model(tmp_path, current_snapshot):
    case = load_snapshot(current_snapshot)["cases"][-1]
    assert case["hits"] == []
    stub = Stub()
    budget = CallBudget(tmp_path / "attempts.jsonl")
    result = generate_case(case, stub, budget)
    assert result["completed"] is True
    assert result["rejected"] is True
    assert result["done"]["code"] == 40003
    assert stub.calls == budget.count == 0
    assert result["model_called"] is False


def test_local_proxy_override_is_restored_on_error(monkeypatch):
    import os
    monkeypatch.setenv("HTTP_PROXY", "http://example.invalid:8080")
    monkeypatch.delenv("no_proxy", raising=False)
    monkeypatch.setenv("NO_PROXY", "original.example")
    with pytest.raises(RuntimeError):
        with without_proxies():
            assert "HTTP_PROXY" not in os.environ
            assert os.environ["NO_PROXY"] == "127.0.0.1,localhost"
            raise RuntimeError("exit")
    assert os.environ["HTTP_PROXY"] == "http://example.invalid:8080"
    assert os.environ["NO_PROXY"] == "original.example"
    if os.name != "nt":
        assert "no_proxy" not in os.environ
