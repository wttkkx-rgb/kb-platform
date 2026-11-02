"""Mechanical citation checks; never substitute for semantic review."""
import re


def audit_citations(answer, citations, hits):
    markers = sorted({int(n) for n in re.findall(r"\[(\d+)\]", answer)})
    invalid_markers = [n for n in markers if not 1 <= n <= len(hits)]
    invalid_entries = []
    valid = set()
    for citation in citations:
        index = citation.get("index")
        if not isinstance(index, int) or not 1 <= index <= len(hits):
            invalid_entries.append(index)
            continue
        hit = hits[index - 1]
        if (index not in markers or citation.get("docId") != hit["doc_id"]
                or citation.get("segmentId") != hit["segment_id"]
                or citation.get("snippet") != hit["content"][:200] or index in valid):
            invalid_entries.append(index)
        else:
            valid.add(index)
    missing = [n for n in markers if 1 <= n <= len(hits) and n not in valid]
    return {"invalid_markers": invalid_markers, "invalid_entries": invalid_entries,
            "markers_without_citation": missing, "valid_entry_count": len(valid),
            "has_valid_citation": bool(valid)}
