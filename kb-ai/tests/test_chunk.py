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


def test_heading_path_comes_from_the_starting_block():
    """跨 block 的切片取**起始 block** 的定位信息（实现里写明了这个取舍）。"""
    blocks = [
        Block(text="A" * 30, page_no=1, heading_path="第一章"),
        Block(text="B" * 30, page_no=2, heading_path="第二章"),
    ]
    chunks = split(blocks, chunk_size=40, chunk_overlap=0)
    assert chunks[0].heading_path == "第一章"
    assert chunks[-1].heading_path == "第二章"


@pytest.mark.parametrize("size,overlap", [(0, 0), (-1, 0), (10, 10), (10, 20)])
def test_invalid_sizes_are_rejected(size, overlap):
    """overlap ≥ size 会让缓冲永远推进不了（每片都从头开始），必须直接拒绝。"""
    with pytest.raises(ValueError):
        split([Block(text="内容")], chunk_size=size, chunk_overlap=overlap)
