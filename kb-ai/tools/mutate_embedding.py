"""变异验证：embedding 接线（vector / hybrid / ingest 向量化）的关键断言都要有能让它变红的改法。

跑法（在 kb-ai 目录下）：
    <venv>/Scripts/python.exe tools/mutate_embedding.py

原则与 `mutate_segment.py` 一致：每次只改一处；原文读进内存、finally 里写回、
还原后**逐字节比对**（不依赖 git 还原，工作区本来就有未提交改动）。
"""

from __future__ import annotations

import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent  # kb-ai/
PY = sys.executable

# (说明, 文件, 原文片段, 变异后片段, 目标用例)
MUTATIONS = [
    (
        "M1 向量通道升序（余弦大的排后面，最相关的掉到最后）",
        "app/store/vector.py",
        "scored.sort(key=lambda item: (-item[1], item[0]))",
        "scored.sort(key=lambda item: (item[1], item[0]))",
        "tests/test_vector_store.py::test_rank_orders_by_cosine_descending",
    ),
    (
        "M2 丢掉 `sim > 0` 过滤（正交/负相关的切片也被当命中召回）",
        "app/store/vector.py",
        "        if similarity > 0.0:",
        "        if True:",
        "tests/test_vector_store.py::test_rank_drops_scores_below_or_equal_zero",
    ),
    (
        "M3 打包成大端（BLOB 解出来是错的数）",
        "app/store/vector.py",
        '_FMT = "<%df"',
        '_FMT = ">%df"',
        "tests/test_vector_store.py::test_pack_is_float32_little_endian",
    ),
    (
        "M4 vector-only 的分数走 min-max（把'唯一一条 0.3'谎报成 1.0，丢掉绝对相似度的语义）",
        "app/retrieval.py",
        "        pairs = [\n            (segment_id, max(0.0, min(1.0, score)))\n            for segment_id, score in vector_scores.items()\n        ]",
        "        pairs = [(segment_id, score) for segment_id, score in vector_scores.items()]\n"
        "        normalized = bm25.normalize_scores(pairs)\n"
        "        pairs = [(segment_id, normalized.get(segment_id, 0.0)) for segment_id, _ in pairs]",
        "tests/test_retrieve_api.py::test_vector_score_is_absolute_cosine_not_minmax",
    ),
    (
        "M5 向量通道跳过不带向量的切片这一层被删（半成品数据混进检索）",
        "app/store/vector.py",
        "        if blob is None:\n            continue",
        "        if False:\n            continue",
        "tests/test_vector_store.py::test_rank_skips_rows_without_vector",
    ),
    (
        "M6 ingest 的向量化条件反转（provider 配了反而不写向量）",
        "app/ingest/service.py",
        "        provider = build_provider(settings)\n        if provider.configured:",
        "        provider = build_provider(settings)\n        if not provider.configured:",
        "tests/test_ingest.py::test_ingest_with_embedding_writes_vectors",
    ),
]


def run(target: str) -> tuple[int, str]:
    args = [PY, "-m", "pytest", "-p", "no:cacheprovider", *target.split()]
    proc = subprocess.run(args, cwd=ROOT, capture_output=True, text=True, encoding="utf-8", errors="replace")
    tail = [line for line in proc.stdout.splitlines() if "passed" in line or "failed" in line or "error" in line]
    return proc.returncode, tail[-1] if tail else "(无汇总行)"


def main() -> int:
    failures: list[str] = []
    for name, rel, old, new, target in MUTATIONS:
        path = ROOT / rel
        original = path.read_text(encoding="utf-8")
        if original.count(old) != 1:
            print(f"!! {name}: 原文片段在 {rel} 里出现 {original.count(old)} 次，无法唯一定位")
            failures.append(name)
            continue

        try:
            path.write_text(original.replace(old, new), encoding="utf-8")
            code, summary = run(target)
        finally:
            path.write_text(original, encoding="utf-8")
            restored = path.read_text(encoding="utf-8")
            if restored != original:
                print(f"!! {name}: 还原后与原文件不一致 —— 立刻停下")
                return 2

        # 退出码 4 = usage error（没收集到用例），此时**一个用例都没跑**。
        # 判成"红"等于拿"什么都没验"当证据（LESSONS 115）。
        if code == 4:
            verdict = "★ 退出码 4 —— 用例没跑起来，不算红"
        elif code == 0:
            verdict = "★ 绿 —— 这条断言没钉住它"
        else:
            verdict = "红（符合预期）"
        print(f"{verdict} | {name}\n     {summary}")
        if code in (0, 4):
            failures.append(name)

    print("\n" + ("全部变异都变红了" if not failures else f"有 {len(failures)} 个变异没变红：{failures}"))
    return 0 if not failures else 1


if __name__ == "__main__":
    raise SystemExit(main())