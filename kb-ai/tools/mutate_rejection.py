"""变异验证：拒答臂二（模型自己说答不了 → 记成拒答）的两条断言各配一个改法。

跑法（在 kb-ai 目录下）：
    <venv>/Scripts/python.exe tools/mutate_rejection.py

判据与 `mutate_chunk_heading.py` 一致：退出码 4（usage error）单独判，不当红。
"""

from __future__ import annotations

import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent  # kb-ai/，不是 tools/
PY = sys.executable

EXIT_USAGE_ERROR = 4

# (说明, 文件, 原文片段, 变异后片段, 目标用例)
MUTATIONS = [
    (
        "M1 不判「模型自己说答不了」（回到 done.rejected 恒 false，拒答率恒 0）",
        "app/chat/pipeline.py",
        "    if _is_semantic_rejection(answer, citations):",
        "    if False:",
        "tests/test_chat_api.py::test_model_saying_no_context_is_recorded_as_a_rejection",
    ),
    (
        "M2 只看那八个字、不看有没有引用（把「顺带提到依据不足」的正常回答记成拒答）",
        "app/chat/pipeline.py",
        "    return not citations and NO_CONTEXT_TEXT in answer",
        "    return NO_CONTEXT_TEXT in answer",
        "tests/test_chat_api.py::test_answer_that_mentions_no_context_but_cites_a_segment_is_not_a_rejection",
    ),
]


def run(target: str) -> tuple[int, str]:
    args = [PY, "-m", "pytest", "-p", "no:cacheprovider", *target.split()]
    proc = subprocess.run(args, cwd=ROOT, capture_output=True, text=True,
                          encoding="utf-8", errors="replace")
    tail = [line for line in proc.stdout.splitlines()
            if "passed" in line or "failed" in line or "error" in line]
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
            if path.read_text(encoding="utf-8") != original:
                print(f"!! {name}: 还原后与原文件不一致 —— 立刻停下")
                return 2

        if code == EXIT_USAGE_ERROR:
            verdict = "★ 退出码 4 —— 用例没跑起来，不算红"
        elif code == 0:
            verdict = "★ 绿 —— 这条断言没钉住它"
        else:
            verdict = "红（符合预期）"
        print(f"{verdict} | {name}\n     {summary}")
        if code in (0, EXIT_USAGE_ERROR):
            failures.append(name)

    print("\n" + ("全部变异都变红了" if not failures
                  else f"有 {len(failures)} 个变异没变红：{failures}"))
    return 0 if not failures else 1


if __name__ == "__main__":
    raise SystemExit(main())
