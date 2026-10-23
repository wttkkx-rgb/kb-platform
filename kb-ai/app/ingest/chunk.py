"""切片：把解析出来的 blocks 按 `chunkSize` / `chunkOverlap` 切成检索单元。

【两个参数是什么，为什么必须带 overlap】
  - `chunkSize`（字符数）：单片的目标长度。太小 → 一句话被拆散，语义不完整；
    太大 → 一个片段里混进多个主题，生成时把无关内容喂给模型。
  - `chunkOverlap`：相邻两片的重叠长度。**必须有**，因为"答案刚好横跨切片边界"
    是最常见的一类检索失败：前一片有主语、后一片有结论，各自都不完整，
    结果两个都排不进 topK。重叠让那句话至少在一整片里出现一次。

【为什么按 block（段落/标题边界）切，而不是纯按字符数硬切】
段落是作者给的语义边界。硬切会把"3.2 年假"这个标题与它的第一句话切开，
切片的 `heading_path` 就只能填一个空值或者错的值。先按 block 累积、
只在超长时才对 block 内部切，能最大程度保住这个信息。

【overlap 与 heading_path 的冲突（2026-10-23 改过，判据写在这里）】
第一版的取舍是"一片跨了两个 block 时，heading_path 取起始 block"，
理由是"真正的新内容仍从新 block 开始"。这个理由只对**不换标题**的情况成立。

真机上的表现（`demo/docs/01-员工手册.md`，chunk_size=500）：
    [1] 492字  「员工手册（2026 版） > 第二章 考勤 > 2.3 加班与调休」
        正文其实是 2.3 加班与调休 + 第三章 休假 + 3.1 年假（含年假天数表）+ 3.2 病假开头
用户问「年假有几天」，召回并引用的就是这一片 —— 答案是对的，但引用写着"考勤 > 加班与调休"。
点开引用跳过去，看到的是加班审批，不是年假表。**引用溯源在这一刻失效了**，
而它恰恰是企业知识库相对通用大模型唯一值钱的东西。

现在的规则：**标题变了就是硬边界**。
  - 标题变化时立刻 flush，且**不保留 overlap 尾巴** —— 尾巴属于上一节，
    带进新一片等于把上一节的正文塞进标注为"下一节"的片里，正是要消灭的那种错位；
  - 同一个标题下的多个 block 仍然累积（表格一行一个 block，逐行切会把一张表拆散）。
代价是片数变多（一节一片）。这个代价是愿意付的：裁剪精度换的是**引用的可信度**。
"""

from __future__ import annotations

from dataclasses import dataclass

from .parse import Block

# 中文句末标点 —— 超长段落优先在这些位置切开，让切片尽量落在句子边界上。
_SENTENCE_ENDS = "。！？；!?;\n"

# 句末标点必须落在一片的后半段才认它。
# 若允许在很靠前的位置切（比如第 3 个字就是句号），切片数会成倍增长
# （一篇 5000 字的文档变成几百片），而那些片太短、答不出问题。
_MIN_SENTENCE_CUT_RATIO = 0.5


@dataclass
class Chunk:
    """一个待入库的切片。`index` 就是 `chunk_index`。"""

    text: str
    index: int
    page_no: int | None
    heading_path: str | None


def split(blocks: list[Block], chunk_size: int, chunk_overlap: int) -> list[Chunk]:
    """切分。返回的 `index` 从 0 连续递增。"""
    if chunk_size <= 0:
        raise ValueError("chunk_size 必须为正")
    if chunk_overlap < 0 or chunk_overlap >= chunk_size:
        # 与 config 的校验同一条理由：overlap ≥ size 会让缓冲永远推进不了
        raise ValueError("chunk_overlap 必须 ≥ 0 且小于 chunk_size")

    chunks: list[Chunk] = []
    buffer = ""
    origin_page: int | None = None
    origin_heading: str | None = None
    # buffer 里是否只剩上片的 overlap 尾巴。是的话，下一次追加正文时
    # 要用新 block 的 page/heading 覆盖 —— 否则新一片会顶着上一片的定位信息。
    pending_origin = True
    # buffer 里是否**只有**上片的 overlap 尾巴（不含任何本节正文）。
    # 用它区分"这一节已经攒了正文、该 flush"与"只有尾巴、直接扔掉"。
    tail_only = False

    def flush(keep_overlap: bool = True) -> None:
        nonlocal buffer, pending_origin, tail_only
        text = buffer.strip()
        if text:
            chunks.append(
                Chunk(text=text, index=len(chunks), page_no=origin_page, heading_path=origin_heading)
            )
        if keep_overlap and chunk_overlap > 0 and len(buffer) > chunk_overlap:
            buffer = buffer[-chunk_overlap:]
            tail_only = True
        else:
            buffer = ""
            tail_only = False
        pending_origin = True

    for block in blocks:
        for piece in _split_long_block(block.text, chunk_size):
            heading_changed = block.heading_path != origin_heading
            if buffer.strip() and heading_changed:
                if tail_only:
                    # 手上只有上一节的尾巴：扔掉即可，不必为它单独出一片
                    # （那样的片会和上一片几乎重复，只是多一条噪声）。
                    buffer = ""
                    tail_only = False
                    pending_origin = True
                else:
                    flush(keep_overlap=False)
            elif buffer and len(buffer) + len(piece) + 1 > chunk_size:
                flush()
            if pending_origin:
                origin_page = block.page_no
                origin_heading = block.heading_path
                pending_origin = False
            buffer = f"{buffer}\n{piece}" if buffer else piece

    # 最后一片：收尾时不保留 overlap（它后面没有片了）
    text = buffer.strip()
    if text:
        chunks.append(Chunk(text=text, index=len(chunks), page_no=origin_page, heading_path=origin_heading))
    return chunks


def _split_long_block(text: str, chunk_size: int) -> list[str]:
    """单个 block 超过 chunk_size 时，在句子边界上切开。

    pdf 的一页若无空行，解析出来就是一大块 —— 不切的话这一片可能几千字，
    而用户配置的 chunkSize 是 500，等于配置失效。

    【第一版错在哪（留作判据）】原先写成"一边累加一边等标点"：
    `if 累积长度 >= chunk_size and 当前字符是标点: 切`。它的错在于
    **累积长度会先越过 chunk_size**，等到下一个标点时才切，于是切出来的片
    长度 > chunk_size，接着被下面的定长兜底再切一刀 —— 刚保住的句子边界又被切碎。
    实测：`"第一句话。" * 10`、chunk_size=12 时第一片是 `第一句话。第一句话。第一`
    （12 字硬切），而正确答案是 `第一句话。第一句话。`（10 字，落在句末）。

    现在改成**先找切点再切**：窗口取 (start, start+chunk_size]，
    在窗口后半段里从后往前找出最后一个句末标点；找不到就硬切在窗口末端。
    这样"片长 ≤ chunk_size"与"片尽量收在句子边界"不再互相破坏。
    """
    stripped = text.strip()
    if len(stripped) <= chunk_size:
        return [stripped] if stripped else []

    total = len(stripped)
    pieces: list[str] = []
    start = 0
    while start < total:
        end = min(start + chunk_size, total)
        if end >= total:
            # 剩下的不够一片，全部收下 —— 这一片必然 ≤ chunk_size。
            pieces.append(stripped[start:end].strip())
            break
        cut = _sentence_cut(stripped, start, end, chunk_size)
        pieces.append(stripped[start:cut].strip())
        start = cut
    return [piece for piece in pieces if piece]


def _sentence_cut(text: str, start: int, end: int, chunk_size: int) -> int:
    """在 `(start, end]` 里找最后一个句末标点，返回它**之后**的位置。

    找不到就返回 `end`（硬切）。返回值严格大于 `start`，所以调用方的
    `start = cut` 一定能推进 —— 不会像"overlap ≥ size"那样死循环。
    """
    floor = start + max(1, int(chunk_size * _MIN_SENTENCE_CUT_RATIO))
    for index in range(end - 1, floor - 1, -1):
        if text[index] in _SENTENCE_ENDS:
            return index + 1
    return end
