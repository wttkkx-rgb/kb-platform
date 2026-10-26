"""把「问题 + 召回片段 + 历史」拼成 chat messages。

【为什么单独一个文件，而不是塞进 provider】
这里有一条**跨文件的契约**：编号 `[n]` 的含义。
  - 本文件负责**把片段编成 1..N 并让模型在答案里标注 `[n]`**；
  - `app/chat/pipeline.py::_citations` 负责**把答案里的 `[n]` 翻回第 N 条片段**。

两边只要有一处对不上，症状是"答案看起来很对，但引用列表是空的"（模型没被要求标注），
或者"引用指到了错的那一条"（编号顺序不一致）。**这种失效不会报错**，
所以两个方向都在各自的文件里写明了对方的存在。改这里时同步看那边那个函数。

【为什么片段正文要截断，却**不能**丢掉某一整条】
`_citations` 是按 `segments[n-1]` 反查的 —— 一旦"少给模型几条"，编号就与真实片段错位，
模型引 `[4]` 会拿到第 4 条，而它看到的第 4 条其实是第 5 条的内容。**宁可截短，不能跳号。**
所以这里的取舍是：逐条截断（`MAX_SEGMENT_CHARS`），条数一条不动。

【为什么 system 里要明说"不许用资料之外的知识"】
不写这句时，模型会很自然地用自己的常识补全 —— 而企业知识库问答的价值恰恰在
"答案可追溯到某份文档"。用户拿着一个看起来合理、实际来自模型预训练的答案去办事，
比被告知"未找到相关依据"危险得多。
"""

from __future__ import annotations

from typing import Any, Sequence

from ..schemas import ChatHistoryItem, Segment

#: 系统提示。**这几条都不能省**：
#:   ① 只依据资料 → 决定"答不出来"会不会被编出来；
#:   ② 没有就说「未找到相关依据」→ 与 `chat/pipeline.py::NO_CONTEXT_TEXT` 同一句文案，
#:      让"模型自己判断答不了"与"没有召回"给用户看到的是同一句话（前端不用特判）；
#:   ③ 用 `[n]` 标注 → 引用列表的唯一来源；
#:   ④ 只标"确实依据了"的资料 → 防小模型乱点无关段落当引用（2026-10-24 加：
#:      实测 qwen2.5:3b 会从 top-5 里挑两条与答案无关的段落标出来，引用卡片看着牛头不对马嘴）；
#:   ⑤ 不编造编号 → 越界编号虽然会被丢弃，但那是兜底，不是许可；
#:   ⑥ 表格/多档位要逐项列全 → 2026-10-26 实测：年假问题召回到了 5/7/10 天完整表格，
#:      qwen2.5:3b 却只回"按累计工龄计算，[1]"——"回答简洁"被理解成"只给一句概括"。
SYSTEM_PROMPT = (
    "你是企业知识库的问答助手。你只能依据用户提供的【资料】回答，"
    "不要使用资料之外的知识，也不要根据常识补全。"
    "资料里没有提到的内容，直接回答「未找到相关依据」，不要猜测。"
    "每个结论后面用 [n] 标注它依据的是第几条资料（n 就是【资料】里的编号）；"
    "只在你确实依据了某条资料作答时才标注它，与答案无关的资料一律不要标注；"
    "不要标注资料里不存在的编号。"
    "回答完整、直接，使用与提问相同的语言。"
    "资料里如果有表格，把表格逐行写成短句或列表，不要只回答一句概括。"
    "引用标记 [n] 放在对应结论的句末。"
)

#: 单条片段给模型看多少字。默认切片长度是 500，这里留一倍余量；
#: 裁到 1200 是为了"片段被正确配置成 5000 时不至于把上下文撑爆"，
#: 而 `topK` 上限 20 → 最坏 24000 字，仍在主流模型的上下文里。
MAX_SEGMENT_CHARS = 1200

#: 允许进 messages 的历史角色。**白名单而不是黑名单**：
#: 历史来自 Java 库里的会话记录，任何意外角色（比如伪造的 `system`）都不该被塞进上下文。
_ALLOWED_HISTORY_ROLES = ("user", "assistant")


def build_messages(
    *,
    question: str,
    segments: Sequence[Segment],
    history: Sequence[ChatHistoryItem] = (),
    system_prompt: str = SYSTEM_PROMPT,
) -> list[dict[str, Any]]:
    """产出 OpenAI 兼容的 `messages` 数组（system → 历史 → 本轮 user）。"""
    messages: list[dict[str, Any]] = [{"role": "system", "content": system_prompt}]

    for item in history:
        role = (item.role or "").strip().lower()
        content = (item.content or "").strip()
        if role not in _ALLOWED_HISTORY_ROLES or not content:
            # 空内容的历史没有任何信息量，而某些上游会因此 400（"content 不能为空"）
            continue
        messages.append({"role": role, "content": content})

    messages.append({"role": "user", "content": user_content(question=question, segments=segments)})
    return messages


def user_content(*, question: str, segments: Sequence[Segment]) -> str:
    """本轮的 user 消息：资料（带编号）+ 问题。

    编号从 **1** 开始、与 `segments` 的顺序严格一致 —— 这是与
    `chat/pipeline.py::_citations` 的唯一约定。
    """
    if not segments:
        # 理论上到不了这里：`api/chat.py` 在"一个片段都没召回"时走拒答路径、不开流。
        # 留着这段是为了万一有人改了那条判断，模型会看到一句明确的话而不是空资料区。
        return f"【资料】\n（没有检索到任何资料）\n\n【问题】\n{question}"

    blocks = []
    for index, segment in enumerate(segments, start=1):
        blocks.append(f"[{index}] {_title_line(segment)}\n{_clip(segment.content)}")
    return "【资料】\n" + "\n\n".join(blocks) + f"\n\n【问题】\n{question}"


def _title_line(segment: Segment) -> str:
    """片段的一行出处信息。缺哪项就不写哪项，不填占位符 —— 占位符会被模型当成正文。"""
    parts = [segment.docTitle or "（无标题）"]
    if segment.headingPath:
        parts.append(segment.headingPath)
    if segment.pageNo is not None:
        parts.append(f"第 {segment.pageNo} 页")
    return "｜".join(parts)


def _clip(content: str) -> str:
    text = (content or "").strip()
    if len(text) <= MAX_SEGMENT_CHARS:
        return text
    return text[:MAX_SEGMENT_CHARS] + "…（片段已截断）"
