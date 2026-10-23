"""向量工具：打包入库（float32 BLOB）、余弦相似度、候选集排序。

【为什么向量不单独建表、不引向量库（2026-10-23 定）】
本机没有 Docker，演示数据量级（几百片）下暴力余弦是毫秒级的；
把向量作为 `chunk.vector` 的一列（BLOB）与切片元数据同库同事务，
换真向量库时整列迁出即可。单独建表/引库会带来第二个数据源 ——
"库里有、向量里没有"这类不一致不会报错，只会让向量通道静默召回不到。

【相似度口径 —— 与 bm25 同一条"score > 0 才算命中"】
余弦相似度 ∈ [-1, 1]，对文本 embedding 模型基本恒 ≥ 0。
`sim <= 0` 的切片（正交/负相关）与 bm25 里"一个查询词都没命中"是同一类：
不是"算出来了、分数低"，而是"没有匹配证据"。所以这里丢掉，
保持两个通道的 `hit` 语义一致（§3.7.2 的命中率拿它算）。

【为什么分数不归一化】
余弦本身是 0~1 的绝对相似度，跨查询可比 —— 这正是 §4.2 的 `top_score`
（DECIMAL(6,5)）要的东西。bm25 需要 min-max 是因为它的分无上界；
余弦再归一回 min-max 反而把"这一批都不太像"映射成 1.0，丢掉语义。
"""

from __future__ import annotations

import math
import struct
from typing import Any, Sequence

#: float32 小端。x86 的原生顺序，但显式写死：换平台（ARM 大端）也不歧义。
#: float32 是 embedding 服务的默认精度，还能把 BLOB 体积砍半。
_FMT = "<%df"


def pack(vector: Sequence[float]) -> bytes:
    """向量 → BLOB（float32 little-endian）。"""
    values = [float(value) for value in vector]
    if not values:
        raise ValueError("空向量不能入库")
    return struct.pack(_FMT % len(values), *values)


def unpack(blob: bytes) -> list[float]:
    """BLOB → 向量。与 `pack` 互逆。"""
    size = len(blob) // 4
    return list(struct.unpack(_FMT % size, blob))


def cosine(a: Sequence[float], b: Sequence[float]) -> float:
    """余弦相似度。任一向量为零向量返回 0.0 —— 零范数下余弦无定义，
    但"正交"（无关系）比抛错更符合检索语义。"""
    if len(a) != len(b):
        raise ValueError(f"维度不一致：{len(a)} vs {len(b)}")
    dot = sum(x * y for x, y in zip(a, b))
    norm_a = math.sqrt(sum(x * x for x in a))
    norm_b = math.sqrt(sum(y * y for y in b))
    if norm_a == 0.0 or norm_b == 0.0:
        return 0.0
    return dot / (norm_a * norm_b)


def rank(rows: Sequence[Any], query_vector: Sequence[float], top_k: int) -> list[tuple[str, float]]:
    """在**可见候选集**（`db.visible_rows` 的结果）上按余弦相似度排序。

    只考虑带向量的切片：`vector` 为 NULL 的是 embedding 未配置时期建的，
    不参与向量通道（它们的 bm25 照常可用）。排序键带 `segment_id` 兜底，
    分数并列时次序稳定 —— 与 `bm25.Bm25Index.top` 同一取舍。
    """
    scored: list[tuple[str, float]] = []
    for row in rows:
        blob = row["vector"]
        if blob is None:
            continue
        similarity = cosine(unpack(blob), query_vector)
        if similarity > 0.0:
            scored.append((row["segment_id"], similarity))
    scored.sort(key=lambda item: (-item[1], item[0]))
    return scored[:top_k]