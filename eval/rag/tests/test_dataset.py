import json
import sys
from collections import Counter
from pathlib import Path

import pytest

BASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BASE))
from run import load_dataset


def test_fixed_dataset_counts_and_source_quotes():
    docs, cases = load_dataset(BASE)
    assert len(docs) == 4
    assert Counter(c["category"] for c in cases) == {
        "direct": 12, "paraphrase": 4, "multi": 4, "unanswerable": 4, "scope": 4,
    }
    assert len({c["id"] for c in cases}) == 28


def test_onboarding_gold_covers_every_requested_material():
    _, cases = load_dataset(BASE)
    case = next(c for c in cases if c["id"] == "multi-03")
    gold = "".join(e["quote"] for e in case["evidence"] if e["doc_id"] == "employee")
    for item in ("身份证复印件", "学历证书复印件", "离职证明", "银行卡号", "一寸照片两张"):
        assert item in gold


def test_corpus_tampering_is_rejected(tmp_path):
    import shutil
    shutil.copytree(BASE / "corpus", tmp_path / "corpus")
    shutil.copy2(BASE / "cases.jsonl", tmp_path / "cases.jsonl")
    path = next((tmp_path / "corpus").glob("*.md"))
    path.write_text("changed", encoding="utf-8")
    with pytest.raises(ValueError, match="hash"):
        load_dataset(tmp_path)


@pytest.mark.parametrize("damage", ["duplicate", "quote", "unknown_doc", "hidden_evidence"])
def test_invalid_annotations_fail_before_running(tmp_path, damage):
    import shutil
    shutil.copytree(BASE / "corpus", tmp_path / "corpus")
    cases = [json.loads(line) for line in (BASE / "cases.jsonl").read_text(encoding="utf-8").splitlines()]
    if damage == "duplicate":
        cases[1]["id"] = cases[0]["id"]
    elif damage == "quote":
        cases[0]["evidence"][0]["quote"] = "this quote does not exist"
    elif damage == "unknown_doc":
        cases[0]["evidence"][0]["doc_id"] = "unknown"
    else:
        cases[0]["scope"]["kb_ids"] = []
    (tmp_path / "cases.jsonl").write_text("\n".join(json.dumps(c, ensure_ascii=False) for c in cases), encoding="utf-8")
    with pytest.raises(ValueError):
        load_dataset(tmp_path)
