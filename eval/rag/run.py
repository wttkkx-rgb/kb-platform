"""Offline BM25 baseline using production code and a disposable SQLite database."""
from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timezone
import gc
import hashlib
import importlib.metadata
import json
import platform
from pathlib import Path
import statistics
import subprocess
import sys
import tempfile
import time

from metrics import evidence_scores, normalize, percentile, scope_violations

BASE = Path(__file__).resolve().parent
REPO = BASE.parents[1]
CATEGORIES = {"direct", "paraphrase", "multi", "unanswerable", "scope"}
ANSWERABLE = {"direct", "paraphrase", "multi"}


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _strings(value):
    return isinstance(value, list) and all(isinstance(v, str) and v.strip() for v in value)


def load_dataset(base):
    """Validate hashes and gold anchors before loading production code or writing data."""
    base = Path(base)
    corpus = (base / "corpus").resolve()
    manifest = json.loads((corpus / "manifest.json").read_text(encoding="utf-8"))
    if manifest.get("version") != 1:
        raise ValueError("unsupported corpus version")
    docs = manifest["documents"]
    by_id = {}
    for doc in docs:
        path = (corpus / doc["file"]).resolve()
        if not path.is_relative_to(corpus) or path.suffix != ".md":
            raise ValueError("corpus files must be local Markdown inside corpus/")
        if not doc["id"] or doc["id"] in by_id or not doc["kb_id"] or not doc["dept_id"]:
            raise ValueError("invalid or duplicate document identity")
        if sha256(path) != doc["sha256"]:
            raise ValueError(f"corpus hash mismatch: {doc['id']}")
        by_id[doc["id"]] = {**doc, "text": normalize(path.read_text(encoding="utf-8"))}
    cases = [json.loads(line) for line in (base / "cases.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]
    if not docs or not cases:
        raise ValueError("empty corpus or cases")
    seen = set()
    for case in cases:
        if not case["id"] or case["id"] in seen or not case["question"].strip() or case["category"] not in CATEGORIES:
            raise ValueError("invalid or duplicate case")
        seen.add(case["id"])
        scope = case["scope"]
        if not _strings(scope["kb_ids"]) or not _strings(scope["dept_ids"]) or not scope["dept_ids"]:
            raise ValueError("invalid scope")
        evidence = case["evidence"]
        if bool(evidence) != (case["category"] in ANSWERABLE):
            raise ValueError("only answerable cases require evidence")
        anchors = set()
        for anchor in evidence:
            doc = by_id.get(anchor["doc_id"])
            quote = normalize(anchor["quote"])
            key = (anchor["doc_id"], quote)
            if not doc or not quote or quote not in doc["text"] or key in anchors:
                raise ValueError(f"invalid source quote: {case['id']}")
            anchors.add(key)
            if doc["kb_id"] not in scope["kb_ids"] or doc["dept_id"] not in scope["dept_ids"]:
                raise ValueError(f"evidence outside allowed scope: {case['id']}")
        if case["category"] == "multi" and len(anchors) < 2:
            raise ValueError("multi cases require multiple evidence anchors")
    return docs, cases


def evaluate(base=BASE, *, chunk_size=500, overlap=80, repeats=3):
    if chunk_size <= 0 or not 0 <= overlap < chunk_size or repeats < 1:
        raise ValueError("require chunk_size > overlap >= 0 and repeats >= 1")
    docs, cases = load_dataset(base)
    # Do not import app.main or get_settings(): they load live environment configuration.
    sys.path.insert(0, str(REPO / "kb-ai"))
    from app.config import Settings
    from app.ingest.parse import parse
    from app.ingest.chunk import split
    from app.retrieval import search
    from app.store import bm25, db

    results = []
    timings = []
    chunk_counts = {}
    with tempfile.TemporaryDirectory(prefix="kb-rag-eval-") as temp:
        settings = Settings(data_dir=Path(temp), embedding_provider="none", llm_provider="none",
                            internal_token="offline-eval-not-a-service-secret", java_base_url="http://127.0.0.1:1",
                            default_chunk_size=chunk_size, default_chunk_overlap=overlap)
        settings.validate()
        db.init_schema(settings.db_path)
        bm25.clear()
        try:
            for doc in docs:
                document = parse(str(Path(base) / "corpus" / doc["file"]), "md", settings.max_document_chars)
                pieces = split(document.blocks, chunk_size, overlap)
                rows = [{"segment_id": db.segment_id_for(doc["id"], 1, p.index),
                         "kb_id": doc["kb_id"], "dept_id": doc["dept_id"], "doc_title": doc["file"],
                         "heading_path": p.heading_path, "page_no": p.page_no,
                         "chunk_index": p.index, "content": p.text} for p in pieces]
                chunk_counts[doc["id"]] = db.replace_document(settings.db_path, doc["id"], 1, rows)
            # Warm segmentation and the corpus token cache before timing. No question tuning.
            search(settings, question="评测预热", kb_ids=sorted({d["kb_id"] for d in docs}),
                   dept_ids=sorted({d["dept_id"] for d in docs}), top_k=5, mode="bm25")
            for case in cases:
                samples = []
                for _ in range(repeats):
                    started = time.perf_counter()
                    found = search(settings, question=case["question"],
                                   kb_ids=case["scope"]["kb_ids"], dept_ids=case["scope"]["dept_ids"],
                                   top_k=5, mode="bm25", enable_rerank=False)
                    samples.append((time.perf_counter() - started) * 1000)
                timings.extend(samples)
                hits = []
                for segment in found.segments:
                    row = db.get_chunk(settings.db_path, segment.segmentId)
                    hits.append({"segment_id": segment.segmentId, "doc_id": segment.docId,
                                 "kb_id": row["kb_id"], "dept_id": row["dept_id"],
                                 "heading_path": segment.headingPath, "content": segment.content,
                                 "score": segment.score})
                results.append({**case, "hits": hits,
                                "scores": {str(k): evidence_scores(hits, case["evidence"], k) for k in (1, 3, 5)},
                                "scope_violations": scope_violations(hits, **case["scope"]),
                                "latency_ms": {"samples": samples, "p50": percentile(samples, 50),
                                               "p95": percentile(samples, 95)}})
        finally:
            bm25.clear()
            # Production db.connect uses SQLite's transaction context, which does not
            # close connections. Finalize unreachable handles before Windows removes
            # this disposable database; do not change the production connector here.
            gc.collect()

    positive = [r for r in results if r["category"] in ANSWERABLE]
    negatives = [r for r in results if r["category"] == "unanswerable"]
    summary = {"case_count": len(cases), "category_counts": dict(Counter(c["category"] for c in cases)),
               "answerable_count": len(positive), "metrics": {},
               "unanswerable_count": len(negatives),
               "unanswerable_with_hits": sum(bool(r["hits"]) for r in negatives),
               "scope_violation_cases": sum(bool(r["scope_violations"]) for r in results),
               "latency_ms": {"sample_count": len(timings), "p50": percentile(timings, 50),
                              "p95": percentile(timings, 95)}}
    for k in (1, 3, 5):
        summary["metrics"][str(k)] = {
            "evidence_recall": statistics.mean(r["scores"][str(k)]["recall"] for r in positive) if positive else None,
            "all_evidence_rate": statistics.mean(r["scores"][str(k)]["all_found"] for r in positive) if positive else None,
        }
    code_files = sorted((REPO / "kb-ai/app").rglob("*.py"))
    try:
        git_head = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True, stderr=subprocess.DEVNULL).strip()
    except (OSError, subprocess.CalledProcessError):
        git_head = None
    return {"schema_version": 1, "created_at_utc": datetime.now(timezone.utc).isoformat(),
            "config": {"mode": "bm25", "top_k": [1, 3, 5], "rerank": False,
                       "chunk_size": chunk_size, "chunk_overlap": overlap, "repeats": repeats,
                       "embedding": "none", "llm": "none", "warmup": True,
                       "bm25_k1": settings.bm25_k1, "bm25_b": settings.bm25_b},
            "environment": {"python": platform.python_version(), "platform": platform.platform(),
                            "jieba": importlib.metadata.version("jieba"), "git_head": git_head,
                            "app_source_sha256": {p.relative_to(REPO).as_posix(): sha256(p) for p in code_files},
                            "evaluator_sha256": {name: sha256(BASE / name) for name in ("run.py", "metrics.py")},
                            "cases_sha256": sha256(Path(base) / "cases.jsonl"),
                            "manifest_sha256": sha256(Path(base) / "corpus/manifest.json")},
            "corpus": [{**doc, "chunks": chunk_counts[doc["id"]]} for doc in docs],
            "summary": summary, "cases": results,
            "not_measured": ["answer_faithfulness", "citation_accuracy", "answer_rejection", "ttft", "end_to_end_latency", "java_authorization"]}


def markdown(report):
    summary = report["summary"]
    lines = ["# 离线 BM25 检索基线", "", "本报告使用固定小样本，结果不代表线上 RAG 整体质量。", "",
             f"- 题目：{summary['case_count']}；有答案题：{summary['answerable_count']}。",
             "- 无模型、无向量、无 HTTP；临时 SQLite，预热后串行测量。", "",
             "| K | 原文依据 Recall@K（逐题宏平均） | 全部依据命中率 |", "|---|---:|---:|"]
    for k, values in summary["metrics"].items():
        fmt = lambda v: f"{v:.2%}" if v is not None else "未测"
        lines.append(f"| {k} | {fmt(values['evidence_recall'])} | {fmt(values['all_evidence_rate'])} |")
    latency = summary["latency_ms"]
    lines += ["", f"- 无答案题存在召回：{summary['unanswerable_with_hits']}/{summary['unanswerable_count']}（误召回观察，不是模型拒答率）。",
              f"- 越范围召回题数：{summary['scope_violation_cases']}（检查所有题目的返回片段）。",
              f"- 检索耗时：P50 {latency['p50']:.3f} ms，P95 {latency['p95']:.3f} ms，样本 {latency['sample_count']}。",
              "- 耗时仅覆盖直接调用 search 的数据库候选集读取、分词与 BM25；不含建库、HTTP、模型或页面渲染。", "",
              "## 逐题结果", "", "| 题号 | 类型 | Recall@5 | 召回数 | 未命中依据序号（从 1 开始） |", "|---|---|---:|---:|---|"]
    for case in report["cases"]:
        score = case["scores"]["5"]
        recall = f"{score['recall']:.2%}" if score["recall"] is not None else "不适用"
        missing = [str(i + 1) for i in range(len(case["evidence"])) if i not in score["matched"]]
        lines.append(f"| {case['id']} | {case['category']} | {recall} | {len(case['hits'])} | {', '.join(missing) or '—'} |")
    lines += ["", "原文、预期依据、完整 Top 5、权限范围、参数和哈希见同名 JSON。",
              "未评估：回答忠实度、引用正确率、实际拒答、首字延迟、端到端延迟和 Java 用户授权。", ""]
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chunk-size", type=int, default=500)
    parser.add_argument("--overlap", type=int, default=80)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--output", type=Path, default=BASE / "reports/baseline",
                        help="report path prefix; writes <prefix>.json and <prefix>.md")
    args = parser.parse_args()
    try:
        report = evaluate(chunk_size=args.chunk_size, overlap=args.overlap, repeats=args.repeats)
    except (ValueError, KeyError, OSError) as exc:
        parser.exit(2, f"Evaluation failed: {exc}\n")
    prefix = args.output.resolve()
    prefix.parent.mkdir(parents=True, exist_ok=True)
    json_path, md_path = Path(str(prefix) + ".json"), Path(str(prefix) + ".md")
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    md_path.write_text(markdown(report), encoding="utf-8")
    print(json.dumps(report["summary"], ensure_ascii=False, indent=2))
    print(f"Reports: {json_path}\n         {md_path}")
    return 1 if report["summary"]["scope_violation_cases"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
