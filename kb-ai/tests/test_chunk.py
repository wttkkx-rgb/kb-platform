"""切片：长度、重叠、定位信息。"""

from __future__ import annotations

import pytest

from app.ingest.chunk import split
from app.ingest.parse import Block


def test_short_block_becomes_one_chunk():
    chunks = split([Block(text="年假有五天", page_no=3, heading_path="3.2 年假")], chunk_size=100, chunk_overlap=10)
    assert len(chunks) == 1
    assert chunks[0].text == "年假有五天"
    assert chunks[0].index == 0
    assert chunks[0].page_no == 3
    assert chunks[0].heading_path == "3.2 年假"


def test_split_keeps_overlap():
    """★ 重叠必须真的发生。

    重叠是"答案横跨切片边界"这类检索失败唯一的补救手段。若实现里把 overlap
    写成了"丢弃多出来的部分"（或干脆没用上参数），切片照样能出来、
    索引照样能建，只有检索质量悄悄变差 —— 所以要有一条断言直接盯住它。
    """
    chunks = split([Block(text="一二三四五六七八九十")], chunk_size=6, chunk_overlap=2)
    assert len(chunks) >= 2
    assert chunks[0].text.endswith("五六"), chunks[0].text
    assert chunks[1].text.startswith("五六"), chunks[1].text


def test_long_block_is_split_at_sentence_boundary():
    """超长 block 优先在句末标点处切开（而不是按固定字数硬切）。

    这条断言是**第一版实现的失败用例**：old code 会先让片长越过 chunk_size、
    等到下一个标点才切，切出来的片（15 字）超过 chunk_size，于是被定长兜底
    再切一刀，刚保住的句子边界又被切碎 —— 第一片变成 `第一句话。第一句话。第一`。
    所以下面两条要一起断言：**每片 ≤ chunk_size**（否则说明切点找错了方向）
    与**非末片收在句末**（否则说明标点没被用上）。
    """
    text = "第一句话。" * 10  # 50 字，句末有标点
    chunks = split([Block(text=text)], chunk_size=12, chunk_overlap=0)
    assert len(chunks) > 1
    assert all(len(piece.text) <= 12 for piece in chunks), [piece.text for piece in chunks]
    # 除最后一片外，每片都应当以句号收尾 —— 说明切在了句子边界上
    for piece in chunks[:-1]:
        assert piece.text.endswith("。"), piece.text


def test_punctuation_in_the_first_half_of_the_window_is_ignored():
    """窗口**前半段**的句末标点不认 —— 认了会切出极短的片。

    `"短。"` 后面跟 30 个无标点的字、chunk_size=10 时，句号落在第 2 个字上。
    不设这个下限的话第一片就是 `"短。"`（2 字），一篇 5000 字的文档会被切成几百片，
    而那些片太短、答不出问题。改坏方式：把 `floor` 拿掉（全窗口搜索），本断言变红。
    """
    chunks = split([Block(text="短。" + "甲" * 30)], chunk_size=10, chunk_overlap=0)
    assert len(chunks[0].text) == 10, chunks[0].text
    assert all(len(piece.text) <= 10 for piece in chunks)


def test_single_long_sentence_is_hard_split():
    """没有标点的超长文本（表格行、OCR 结果）必须被打断，不能让配置失效。"""
    text = "甲" * 100
    chunks = split([Block(text=text)], chunk_size=30, chunk_overlap=0)
    assert len(chunks) == 4  # 30 + 30 + 30 + 10
    assert all(len(piece.text) <= 30 for piece in chunks)


def test_chunk_index_is_continuous():
    chunks = split([Block(text="甲" * 100)], chunk_size=30, chunk_overlap=0)
    assert [piece.index for piece in chunks] == [0, 1, 2, 3]


def test_chunk_never_straddles_two_headings():
    """★ 标题变了就是硬边界 —— 一片只属于一节。

    第一版是"跨 block 累积、heading 取起始 block"，真机上的表现是：问「年假有几天」，
    召回到的那一片标题写着「第二章 考勤 > 2.3 加班与调休」，正文里却装着年假天数表。
    答案对、引用错，点开引用看到的是加班审批。所以这条断言盯的是
    **"正文属于哪一节"与"标题写着哪一节"必须一致**。

    改坏方式：把 `heading_changed` 那个分支去掉（回到"只在超长时 flush"），
    下面第二片会变成 `heading_path == "第一章"` 而正文里同时有 A 和 B，本断言变红。
    """
    blocks = [
        Block(text="A" * 30, page_no=1, heading_path="第一章"),
        Block(text="B" * 30, page_no=2, heading_path="第二章"),
    ]
    chunks = split(blocks, chunk_size=200, chunk_overlap=0)
    assert [piece.heading_path for piece in chunks] == ["第一章", "第二章"]
    assert chunks[0].text == "A" * 30
    assert chunks[1].text == "B" * 30


def test_blocks_under_the_same_heading_still_merge():
    """同一节内的多个 block 仍然累积成一片。

    表格一行就是一个 block（md/docx 解析都这样），逐 block 切会把一张表拆成十几片，
    每片只有一个单元格 —— 那样检索到的"依据"根本没信息量。
    """
    blocks = [
        Block(text="| 累计工龄 | 年假天数 |", heading_path="3.1 年假"),
        Block(text="| 满 1 年不满 3 年 | 5 天 |", heading_path="3.1 年假"),
        Block(text="| 满 5 年及以上 | 10 天 |", heading_path="3.1 年假"),
    ]
    chunks = split(blocks, chunk_size=200, chunk_overlap=0)
    assert len(chunks) == 1
    assert "满 5 年及以上" in chunks[0].text
    assert chunks[0].heading_path == "3.1 年假"


def test_overlap_tail_is_not_carried_across_a_heading_boundary():
    """换标题时不保留 overlap 尾巴。

    尾巴是上一节的正文。把它带进新的一片，那片就同时犯了两个错：标题是新的、
    开头一句是旧的（正是"引用指向错章节"的另一种形状）。
    这里第一节短到不需要切（20 字 < 30），第二节超长要切 —— 于是换标题那一刻
    手上攒着的是**真正文**，`flush` 走的就是"不留重叠"那条路。
    改坏方式：把换标题处的 `flush(keep_overlap=False)` 改成 `flush()`，
    第二节的第一片会以 `甲` 开头（第一节的尾巴），本断言变红。
    """
    blocks = [
        Block(text="甲" * 20, heading_path="第一章"),
        Block(text="乙" * 40, heading_path="第二章"),
    ]
    chunks = split(blocks, chunk_size=30, chunk_overlap=10)
    second = [piece for piece in chunks if piece.heading_path == "第二章"]
    assert second, "第二章应当有自己的片"
    assert "甲" not in second[0].text, second[0].text


@pytest.mark.parametrize("size,overlap", [(0, 0), (-1, 0), (10, 10), (10, 20)])
def test_invalid_sizes_are_rejected(size, overlap):
    """overlap ≥ size 会让缓冲永远推进不了（每片都从头开始），必须直接拒绝。"""
    with pytest.raises(ValueError):
        split([Block(text="内容")], chunk_size=size, chunk_overlap=overlap)
