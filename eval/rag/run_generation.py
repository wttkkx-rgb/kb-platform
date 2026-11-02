"""Fixed-context local model evaluation, with a strict request budget."""
from __future__ import annotations

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import importlib.metadata
import json
import os
from pathlib import Path
import platform
import sys
import time

from generation_metrics import audit_citations
from metrics import percentile, scope_violations
from run import BASE, REPO, load_dataset, sha256

sys.path.insert(0, str(REPO / "kb-ai"))
MODEL = "qwen2.5:3b"
LOCAL_API = "http://127.0.0.1:11434"


def now():
    return datetime.now(timezone.utc).isoformat()


class CallBudget:
    def __init__(self, path, limit=28):
        if not 0 <= limit <= 28:
            raise ValueError("maximum 28 attempts")
        self.path = Path(path)
        if self.path.exists():
            raise ValueError("attempt journal already exists; no implicit retry/resume")
        self.limit = limit
        self.count = 0
        self.seen = set()

    def reserve(self, case_id):
        if case_id in self.seen or self.count >= self.limit:
            raise ValueError("duplicate case or exhausted model budget")
        # Persist before invoking the provider, even if the network request fails.
        with self.path.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps({"attempt": self.count + 1, "case_id": case_id, "at_utc": now()}) + "\n")
            stream.flush()
            os.fsync(stream.fileno())
        self.count += 1
        self.seen.add(case_id)


def load_snapshot(path):
    docs, cases = load_dataset(BASE)
    report = json.loads(Path(path).read_text(encoding="utf-8"))
    environment = report["environment"]
    for name, expected in [("cases.jsonl", environment["cases_sha256"]),
                           ("corpus/manifest.json", environment["manifest_sha256"])]:
        if sha256(BASE / name) != expected:
            raise ValueError(f"snapshot hash mismatch: {name}")
    for name, expected in environment["app_source_sha256"].items():
        source = (REPO / name).resolve()
        if not source.is_relative_to(REPO / "kb-ai/app") or sha256(source) != expected:
            raise ValueError(f"snapshot source hash mismatch: {name}")
    for name, expected in environment["evaluator_sha256"].items():
        source = (BASE / name).resolve()
        if not source.is_relative_to(BASE) or sha256(source) != expected:
            raise ValueError(f"snapshot evaluator hash mismatch: {name}")
    actual = report["cases"]
    if len(actual) != len(cases) or len(actual) > 28:
        raise ValueError("snapshot case count mismatch")
    by_doc = {d["id"]: d for d in docs}
    for original, case in zip(cases, actual):
        if any(original[key] != case[key] for key in ("id", "question", "category", "scope", "evidence")):
            raise ValueError("snapshot annotations mismatch")
        if len(case["hits"]) > 5 or scope_violations(case["hits"], **case["scope"]):
            raise ValueError("snapshot contains invalid retrieval scope")
        for hit in case["hits"]:
            doc = by_doc.get(hit["doc_id"])
            if not doc or (hit["kb_id"], hit["dept_id"]) != (doc["kb_id"], doc["dept_id"]) or not hit["content"]:
                raise ValueError("snapshot contains invalid source metadata")
    return report


def generate_case(case, provider, budget):
    from app.chat.pipeline import stream_events
    from app.retrieval import SearchResult
    from app.schemas import Segment

    called = False
    model_parts = []

    class Once:
        configured = True
        name = "budgeted-local-model"

        def stream_answer(self, **kwargs):
            nonlocal called
            budget.reserve(case["id"])
            called = True
            for chunk in provider.stream_answer(**kwargs):
                model_parts.append(chunk)
                yield chunk

    segments = [Segment(segmentId=h["segment_id"], docId=h["doc_id"],
                        docTitle=h["doc_id"], content=h["content"],
                        headingPath=h["heading_path"], score=h["score"]) for h in case["hits"]]
    # Titles must match production retrieval, not the evaluator's short document ids.
    docs, _ = load_dataset(BASE)
    titles = {d["id"]: d["file"] for d in docs}
    for segment in segments:
        segment.docTitle = titles[segment.docId]
    result = SearchResult(segments=segments, mode="bm25")
    events, answer, citations, errors = [], [], [], []
    done, first_text = None, None
    started = time.perf_counter()
    for name, payload in stream_events(question=case["question"], search_result=result,
                                      history=[], provider=Once(), session_id=None,
                                      message_id=case["id"], trace_id="eval-" + case["id"],
                                      temperature=0, top_k=5):
        elapsed = (time.perf_counter() - started) * 1000
        events.append({"event": name, "data": payload, "elapsed_ms": elapsed})
        if name == "delta":
            answer.append(payload["text"])
            if payload["text"] and first_text is None:
                first_text = elapsed
        elif name == "citation":
            citations = payload["citations"]
        elif name == "error":
            errors.append(payload)
        elif name == "done":
            done = payload
    text = "".join(answer)
    return {"id": case["id"], "category": case["category"], "question": case["question"],
            "answer": text, "raw_model_answer": "".join(model_parts),
            "production_postprocessed": called and text != "".join(model_parts),
            "citations": citations, "events": events, "errors": errors,
            "done": done, "completed": done is not None and not errors,
            "rejected": done.get("rejected") if done else None, "model_called": called,
            "first_text_ms": first_text, "total_generation_ms": (time.perf_counter() - started) * 1000,
            "citation_audit": audit_citations(text, citations, case["hits"]),
            "semantic_review": "pending; structural citation validity is not semantic correctness"}


@contextmanager
def without_proxies():
    """The reused production client honors proxy env; this local-only run must not."""
    names = ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy", "NO_PROXY", "no_proxy")
    saved = {n: os.environ.get(n) for n in names}
    try:
        for n in names:
            os.environ.pop(n, None)
        os.environ["NO_PROXY"] = os.environ["no_proxy"] = "127.0.0.1,localhost"
        yield
    finally:
        for n, value in saved.items():
            if value is not None:
                os.environ[n] = value
            else:
                os.environ.pop(n, None)


def summarize(cases, budget):
    generated = [c for c in cases if c["model_called"] and c["completed"]]
    negative = [c for c in cases if c["category"] == "unanswerable"]
    return {"case_count": len(cases), "model_attempts": budget.count, "completed": sum(c["completed"] for c in cases),
            "errors": sum(not c["completed"] for c in cases),
            "unanswerable_refusal_flags": sum(c["completed"] and c["rejected"] is True and c["done"].get("code") == 40003 for c in negative),
            "unanswerable_count": len(negative),
            "invalid_marker_cases": sum(bool(c["citation_audit"]["invalid_markers"]) for c in cases),
            "invalid_citation_cases": sum(bool(c["citation_audit"]["invalid_entries"] or c["citation_audit"]["markers_without_citation"]) for c in cases),
            "successful_model_cases_with_citation": sum(c["citation_audit"]["has_valid_citation"] for c in generated if not c["rejected"]),
            "model_completed_nonrefusal_count": sum(not c["rejected"] for c in generated),
            "timing_model_completed_count": len(generated),
            "model_first_text_ms_p50": percentile([c["first_text_ms"] for c in generated if c["first_text_ms"] is not None], 50),
            "model_first_text_ms_p95": percentile([c["first_text_ms"] for c in generated if c["first_text_ms"] is not None], 95),
            "model_total_ms_p50": percentile([c["total_generation_ms"] for c in generated], 50),
            "model_total_ms_p95": percentile([c["total_generation_ms"] for c in generated], 95)}


def render(report):
    lines = ["# 本地模型固定上下文生成评测", "", "结构检查不能证明回答正确或引用支持结论；逐题语义复核见独立 review 文件。", "",
             "```json", json.dumps(report["summary"], ensure_ascii=False, indent=2), "```", "",
             "首条有正文 delta 与整条 pipeline 耗时；包括首题，未额外预热，运行前模型是否已加载未知。",
             "answer 为业务 pipeline 最终输出；raw_model_answer 单独保留纯模型输出，以区分表格补全等后处理。",
             "仅统计成功模型调用的耗时分位数，错误另列；不是浏览器首字或端到端耗时。", ""]
    for c in report["cases"]:
        lines += [f"## {c['id']}：{c['question']}", "", c["answer"], "",
                  f"完成={c['completed']}；模型调用={c['model_called']}；拒答标记={c['rejected']}；引用={[v['index'] for v in c['citations']]}", "",
                  f"首字={c['first_text_ms']} ms；总生成={c['total_generation_ms']:.3f} ms。", ""]
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true", help="explicitly run the local model; otherwise print the plan")
    parser.add_argument("--output", type=Path, default=BASE / "reports/generation-qwen2.5-3b")
    args = parser.parse_args()
    baseline_path = BASE / "reports/baseline.json"
    try:
        snapshot = load_snapshot(baseline_path)
        expected = sum(bool(c["hits"]) for c in snapshot["cases"])
        if not args.execute:
            print(f"Plan only: {len(snapshot['cases'])} cases, at most {expected} model requests, no retries. Model={MODEL}; local={LOCAL_API}.")
            return 0
        if args.output.exists():
            raise ValueError("output exists; refusing to overwrite or retry this run")
        import httpx
        response = httpx.get(LOCAL_API + "/api/tags", timeout=5, trust_env=False, follow_redirects=False)
        response.raise_for_status()
        model = next((m for m in response.json()["models"] if m["name"] == MODEL), None)
        if not model:
            raise ValueError("approved local model is not installed")
        from app.llm.credentials import LlmCredential
        from app.llm.openai_compat import OpenAiCompatLlmProvider
        provider = OpenAiCompatLlmProvider(LlmCredential(model=MODEL, base_url=LOCAL_API + "/v1", source="offline-eval"), timeout_seconds=60)
        args.output.mkdir(parents=True, exist_ok=False)
        budget = CallBudget(args.output / "attempts.jsonl")
        report = {"schema_version": 1, "created_at_utc": now(), "model": model,
                  "environment": {"python": platform.python_version(), "httpx": importlib.metadata.version("httpx")},
                  "settings": {"temperature": 0, "top_k": 5, "retries": 0, "max_attempts": 28,
                               "local_api": LOCAL_API, "timeout_seconds": 60,
                               "timeout_scope": "production client read timeout; not an overall deadline"},
                  "baseline_sha256": sha256(baseline_path),
                  "source_hashes": snapshot["environment"]["app_source_sha256"],
                  "evaluator_hashes": {n: sha256(BASE / n) for n in ("run_generation.py", "generation_metrics.py")},
                  "cases": [], "summary": {}}
        with without_proxies():
            for case in snapshot["cases"]:
                report["cases"].append(generate_case(case, provider, budget))
                report["summary"] = summarize(report["cases"], budget)
                # A failed case remains an error; it is never submitted twice.
                (args.output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
                print(f"{len(report['cases'])}/28 {case['id']} completed={report['cases'][-1]['completed']} attempts={budget.count}", flush=True)
        (args.output / "report.md").write_text(render(report), encoding="utf-8")
        print(json.dumps(report["summary"], ensure_ascii=False, indent=2))
        return 1 if report["summary"]["errors"] else 0
    except (ValueError, KeyError, OSError) as exc:
        parser.exit(2, f"Generation evaluation failed: {exc}\n")


if __name__ == "__main__":
    raise SystemExit(main())
