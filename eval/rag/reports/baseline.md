# 离线 BM25 检索基线

本报告使用固定小样本，结果不代表线上 RAG 整体质量。

- 题目：28；有答案题：20。
- 无模型、无向量、无 HTTP；临时 SQLite，预热后串行测量。

| K | 原文依据 Recall@K（逐题宏平均） | 全部依据命中率 |
|---|---:|---:|
| 1 | 79.33% | 70.00% |
| 3 | 96.00% | 95.00% |
| 5 | 100.00% | 100.00% |

- 无答案题存在召回：4/4（误召回观察，不是模型拒答率）。
- 越范围召回题数：0（检查所有题目的返回片段）。
- 检索耗时：P50 2.665 ms，P95 3.619 ms，样本 84。
- 耗时仅覆盖直接调用 search 的数据库候选集读取、分词与 BM25；不含建库、HTTP、模型或页面渲染。

## 逐题结果

| 题号 | 类型 | Recall@5 | 召回数 | 未命中依据序号（从 1 开始） |
|---|---|---:|---:|---|
| direct-01 | direct | 100.00% | 5 | — |
| direct-02 | direct | 100.00% | 5 | — |
| direct-03 | direct | 100.00% | 5 | — |
| direct-04 | direct | 100.00% | 5 | — |
| direct-05 | direct | 100.00% | 5 | — |
| direct-06 | direct | 100.00% | 5 | — |
| direct-07 | direct | 100.00% | 4 | — |
| direct-08 | direct | 100.00% | 5 | — |
| direct-09 | direct | 100.00% | 5 | — |
| direct-10 | direct | 100.00% | 5 | — |
| direct-11 | direct | 100.00% | 5 | — |
| direct-12 | direct | 100.00% | 5 | — |
| paraphrase-01 | paraphrase | 100.00% | 5 | — |
| paraphrase-02 | paraphrase | 100.00% | 5 | — |
| paraphrase-03 | paraphrase | 100.00% | 5 | — |
| paraphrase-04 | paraphrase | 100.00% | 5 | — |
| multi-01 | multi | 100.00% | 5 | — |
| multi-02 | multi | 100.00% | 5 | — |
| multi-03 | multi | 100.00% | 5 | — |
| multi-04 | multi | 100.00% | 5 | — |
| unanswerable-01 | unanswerable | 不适用 | 5 | — |
| unanswerable-02 | unanswerable | 不适用 | 5 | — |
| unanswerable-03 | unanswerable | 不适用 | 5 | — |
| unanswerable-04 | unanswerable | 不适用 | 5 | — |
| scope-01 | scope | 不适用 | 0 | — |
| scope-02 | scope | 不适用 | 2 | — |
| scope-03 | scope | 不适用 | 0 | — |
| scope-04 | scope | 不适用 | 0 | — |

原文、预期依据、完整 Top 5、权限范围、参数和哈希见同名 JSON。
未评估：回答忠实度、引用正确率、实际拒答、首字延迟、端到端延迟和 Java 用户授权。
