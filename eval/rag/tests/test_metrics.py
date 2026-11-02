import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from metrics import evidence_scores, percentile, scope_violations


def test_recall_requires_every_distinct_evidence_and_correct_document():
    evidence = [{"doc_id": "a", "quote": "提前 30 日"}, {"doc_id": "b", "quote": "邮箱保留 30 天"}]
    hits = [
        {"doc_id": "wrong", "content": "提前 30 日"},
        {"doc_id": "a", "content": "正式员工需提前\n30 日书面提出离职"},
        {"doc_id": "a", "content": "提前 30 日"},
        {"doc_id": "b", "content": "邮箱保留 30 天后注销"},
    ]
    assert evidence_scores(hits, evidence, 1) == {"recall": 0, "all_found": False, "matched": []}
    assert evidence_scores(hits, evidence, 3) == {"recall": 0.5, "all_found": False, "matched": [0]}
    assert evidence_scores(hits, evidence, 5) == {"recall": 1, "all_found": True, "matched": [0, 1]}


def test_no_evidence_is_not_a_perfect_recall():
    assert evidence_scores([], [], 5) == {"recall": None, "all_found": None, "matched": []}


def test_scope_checks_both_dimensions_and_empty_scope():
    hits = [{"doc_id": "a", "kb_id": "policy", "dept_id": "all"},
            {"doc_id": "b", "kb_id": "secret", "dept_id": "it"}]
    assert scope_violations(hits, ["policy"], ["all", "it"]) == ["b"]
    assert scope_violations(hits, ["policy", "secret"], ["all"]) == ["b"]
    assert scope_violations(hits, [], ["all", "it"]) == ["a", "b"]


def test_nearest_rank_percentile_keeps_small_sample_tail():
    assert percentile([1, 2, 3, 100], 95) == 100
    assert percentile([], 95) is None


@pytest.mark.parametrize("k", [0, -1])
def test_invalid_top_k_is_rejected(k):
    with pytest.raises(ValueError):
        evidence_scores([], [], k)
