"""Metrics for evidence anchors, independently of retrieval implementation."""
import math


def normalize(text):
    """Ignore whitespace introduced by Markdown parsing and chunk assembly."""
    return "".join(text.split())


def evidence_scores(hits, evidence, k):
    if k <= 0:
        raise ValueError("k must be positive")
    if not evidence:
        return {"recall": None, "all_found": None, "matched": []}
    matched = [i for i, anchor in enumerate(evidence) if any(
        hit["doc_id"] == anchor["doc_id"]
        and normalize(anchor["quote"]) in normalize(hit["content"])
        for hit in hits[:k]
    )]
    return {"recall": len(matched) / len(evidence),
            "all_found": len(matched) == len(evidence), "matched": matched}


def scope_violations(hits, kb_ids, dept_ids):
    return sorted({h["doc_id"] for h in hits
                   if h["kb_id"] not in kb_ids or h["dept_id"] not in dept_ids})


def percentile(values, percent):
    if not 0 < percent <= 100:
        raise ValueError("percent must be in (0, 100]")
    return sorted(values)[math.ceil(len(values) * percent / 100) - 1] if values else None
