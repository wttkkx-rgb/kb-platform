"""变异验证：`/ai/segment` 的每条关键断言都要有一个能让它变红的改法。

跑法（在 kb-ai 目录下）：
    <venv>/Scripts/python.exe <这个文件>

原则与 `mutate_purge.py` 一致：每次只改一处；原文读进内存、finally 里写回、
还原后**逐字节比对**（不依赖 git 还原，工作区本来就有未提交改动）。
"""

from __future__ import annotations

import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent  # kb-ai/，不是 tools/
PY = sys.executable

# (说明, 文件, 原文片段, 变异后片段, 目标用例)
MUTATIONS = [
    (
        "M1 按前缀匹配而不是精确匹配（doc-1-1-0 会取到 doc-1-1-01）",
        "app/store/db.py",
        '"SELECT * FROM chunk WHERE segment_id = ?", (segment_id,)',
        '"SELECT * FROM chunk WHERE segment_id LIKE ? || \'%\'", (segment_id,)',
        "tests/test_segment.py::test_segment_takes_the_exact_id_not_a_prefix",
    ),
    (
        "M2 取不到时返回 200 + 空正文（Java 就没法区分「失效」与「本来就是空」）",
        "app/api/segment.py",
        "    if row is None:",
        "    if False:",
        "tests/test_segment.py::test_segment_not_found_is_404_with_machine_readable_error",
    ),
    (
        "M3 headingPath 错接成 doc_title（引用卡片上的标题路径变成文档名）",
        "app/api/segment.py",
        "        headingPath=row[\"heading_path\"],",
        "        headingPath=row[\"doc_title\"],",
        "tests/test_segment.py::test_segment_returns_content_and_locators",
    ),
    (
        "M4 页码恒为 null（「第 18 页」从引用卡片上消失，且不报任何错）",
        "app/api/segment.py",
        '        pageNo=row["page_no"],',
        "        pageNo=None,",
        "tests/test_segment.py::test_segment_returns_content_and_locators",
    ),
    (
        "M5 没算过的分数填 0.0（前端会显示成「相似度 0」）",
        "app/api/segment.py",
        "        # 分数不是这条切片自己的属性 —— 它是\"某一次检索给这一段的打分\"。",
        "        score=0.0, vectorScore=0.0, bm25Score=0.0, rerankScore=0.0,\n"
        "        # 分数不是这条切片自己的属性 —— 它是\"某一次检索给这一段的打分\"。",
        "tests/test_segment.py::test_segment_scores_are_null_not_zero",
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
