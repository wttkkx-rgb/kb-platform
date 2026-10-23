"""变异验证：每条关键断言都要有一个能让它变红的改法。

跑法（在 kb-ai 目录下）：
    <venv>/Scripts/python.exe <这个文件>

原则：
  - 每次只改一处；改完跑**指定的一条/一组**用例；
  - 改之前把原文读进内存，finally 里写回 —— 不依赖 git 还原（工作区本来就有未提交改动，
    `git checkout` 会把本轮所有编辑一起冲掉）；
  - 还原后**逐字节比对**原文，不一致就崩 —— 不能让"静默残留"活下来。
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
        "M1 去掉 kb_id 的筛选作用（跨库同名 doc_id 会被一起删）",
        "app/store/db.py",
        '    where = "kb_id = ?"\n    params: list[Any] = [kb_id]',
        '    where = "kb_id = ? OR 1 = 1"\n    params: list[Any] = [kb_id]',
        "tests/test_purge.py::test_purge_does_not_touch_same_doc_id_in_another_kb",
    ),
    (
        "M2 空 docIds 退化成整库（删一个文档 → 整个库清空）",
        "app/store/db.py",
        "        if not cleaned:\n            return PurgeResult(0, 0, ())",
        "        if not cleaned:\n            cleaned = []",
        "tests/test_purge.py::test_purge_empty_doc_ids_deletes_nothing tests/test_purge.py::test_purge_blank_doc_ids_deletes_nothing",
    ),
    (
        "M3 摘掉 X-Internal-Token 闸门",
        "app/api/purge.py",
        'dependencies=[Depends(require_internal_token)]',
        "dependencies=[]",
        "tests/test_purge.py -k token",
    ),
    (
        "M4 不做 encode（非 ASCII 头会抛 TypeError → 500）",
        "app/api/purge.py",
        'provided.encode("utf-8"), settings.internal_token.encode("utf-8")',
        "provided, settings.internal_token",
        "tests/test_purge.py::test_purge_accepts_non_ascii_token_without_500",
    ),
    (
        "M5 不丢分词缓存",
        "app/api/purge.py",
        "    bm25.invalidate(result.segment_ids)",
        "    pass  # mutated",
        "tests/test_purge.py::test_purged_document_is_no_longer_retrievable",
    ),
]


def run(target: str) -> tuple[int, str]:
    # 目标里带空格表示多个文件/参数，直接 split 交给 pytest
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
