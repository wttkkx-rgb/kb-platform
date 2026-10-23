"""变异验证：切片"标题归属"这三条断言，每条都要有一个能让它变红的改法。

跑法（在 kb-ai 目录下）：
    <venv>/Scripts/python.exe tools/mutate_chunk_heading.py

原则与其他 mutate_*.py 一致：每次只改一处；原文读进内存、finally 里写回、
还原后逐字节比对（不依赖 git 还原）。

【退出码 4 必须当成"没验到"而不是"红了"】
pytest 的退出码 4 是 usage error（目标用例不存在 / 参数写错），此时**一个用例都没跑**。
把它记成"红（符合预期）"就是在拿"什么都没验"当证据（LESSONS 115）。
所以下面单独判 4，并直接算失败。
"""

from __future__ import annotations

import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent  # kb-ai/，不是 tools/
PY = sys.executable

#: pytest 退出码 4 = usage error（没收集到用例）。
EXIT_USAGE_ERROR = 4

# (说明, 文件, 原文片段, 变异后片段, 目标用例)
MUTATIONS = [
    (
        "M1 忽略标题边界，回到「跨 block 累积、heading 取起始 block」",
        "app/ingest/chunk.py",
        "            heading_changed = block.heading_path != origin_heading",
        "            heading_changed = False",
        "tests/test_chunk.py::test_chunk_never_straddles_two_headings",
    ),
    (
        "M2 换标题时仍保留 overlap 尾巴（上一节的正文进了标着下一节的那片）",
        "app/ingest/chunk.py",
        "                    flush(keep_overlap=False)",
        "                    flush()",
        "tests/test_chunk.py::test_overlap_tail_is_not_carried_across_a_heading_boundary",
    ),
    (
        "M3 每个 block 单独成片（表格被拆成一格一片，检索到的「依据」没有信息量）",
        "app/ingest/chunk.py",
        "            elif buffer and len(buffer) + len(piece) + 1 > chunk_size:",
        "            elif buffer:",
        "tests/test_chunk.py::test_blocks_under_the_same_heading_still_merge",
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
        if code == 0 or code == EXIT_USAGE_ERROR:
            failures.append(name)

    print("\n" + ("全部变异都变红了" if not failures
                  else f"有 {len(failures)} 个变异没变红：{failures}"))
    return 0 if not failures else 1


if __name__ == "__main__":
    raise SystemExit(main())
