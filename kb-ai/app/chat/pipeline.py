"""`/ai/chat` 的事件序列 —— §4.3 + §3.6.5。

【本模块只产出"事件"，不管帧化】
返回 `(event_name, payload)` 二元组，`app/sse.py` 负责变成字节。
这样拆的好处是：事件序列可以被**直接断言**（一个列表就是一次完整回答的轨迹），
不必去解析 SSE 字节流；而帧化那两条"错了不报错"的规则只在一处管。

【本轮哪些事件是真的】
| 事件 | 状态 |
|-|-|
| `start` | 真的（sessionId/messageId/traceId 都来自本次请求） |
| `stage` | 真的（阶段名对应下面真正执行的步骤） |
| `retrieval` | **真的**（走 `app/retrieval.search()`，权限过滤同样生效） |
| `delta`（拒答） | **真的**（"没召回 → 依据不足"是确定性的，不需要模型） |
| `done`（拒答） | **真的**（`rejected=true` + `code=40003 AI_NO_CONTEXT`） |
| `delta`（答案） | 需要 LLM。未配置时**在开流之前就 503**，所以这个分支跑不到 |
| `citation` | 需要从答案里解析 `[n]` 标记 —— 有答案才有，同上 |
| `error` | 真的（生成中途上游失败时发；单测用一个会抛的桩 provider 钉住） |

【拒答为什么不需要模型 —— 以及为什么它的"阶段"还是诚实的】
`grade`（依据够不够）在没有模型的当下被简化成一个确定性判断：**一个片段都没召回
→ 依据不足**。这确实不是模型判的，所以它**不能**冒充"模型看了上下文说不够"。
这里给出的 `stage: grading` 描述的是"正在做这个判断"这件事本身，不是"正在调模型"。
真正的语义级 grade（召回了但答不上来）**本轮没实现**，是已知缺口，
写在 README 与权威文档 §4.5 —— 不写清楚的话，拒答率这个指标会被误读成"模型判定依据不足"。

【为什么先检索、再决定要不要开流（一个重要取舍）】
`StreamingResponse` 一旦开始，HTTP 状态码就固定成 200 了，之后任何失败都只能
变成流里的 `error` 事件。而"本服务没有大模型"这件事**应该在状态码上体现出来** ——
Java 的 `AiClient` 看到非 2xx 会抛 `BizException`，`AiFallbackHandler` 能给浏览器一个
明确的失败，比"200 然后流里说失败了"干净得多。
所以顺序是：**校验 → 检索 → 检查能力 → 才开流**。代价是 `stage: retrieving`
这个事件在流里出现时检索其实已经完成了（它是给前端做过程提示用的）。
这个代价换来的是"能力缺失 = 503"这条清晰的边界，值。
"""

from __future__ import annotations

import logging
import random
import re
import time
from typing import Any, Iterator, Sequence

from ..errors import ApiError
from ..llm import LlmProvider
from ..schemas import ChatHistoryItem, Segment
from ..retrieval import SearchResult

logger = logging.getLogger(__name__)

#: §1.4 / §3.6.5：`40003 AI_NO_CONTEXT 未找到相关依据`。
#: **这是正常业务语义，不是故障** —— Java 侧往统计看板里算"拒答率"用的就是它，
#: 所以这个数字一个字都不能改（改了统计会静默变成 0）。
NO_CONTEXT_CODE = 40003

#: 拒答时给用户看的那句话。与 §3.6.5 的示例逐字一致 ——
#: 前端不需要为它做特判，它就是一串普通的 delta 正文。
NO_CONTEXT_TEXT = "未找到相关依据"

#: 生成中途失败时映射成 Java 的哪个码（§3.6.5 的失败清单里只有这两个是"Python 侧出的"）：
#: 超时 `40001` / 其它不可用 `40002`。**不把异常原文吐给前端**（§4.4：不直抛）。
UPSTREAM_TIMEOUT_CODE = 40001
UPSTREAM_UNAVAILABLE_CODE = 40002

#: `citation.snippet` 的截断长度。它的用途是"侧栏里给个片段摘要"，
#: 不是把整段正文再传一遍（`retrieval` 事件里**刻意不带 content**，见 `_retrieval_item`）。
SNIPPET_MAX_CHARS = 200

#: 答案里引用标记的形态：`[1]`、`[12]`。
_CITATION_MARKER = re.compile(r"\[(\d{1,3})\]")

#: 生成阶段的过程提示文案。写成常量以便测试直接引用（免得测试里再抄一遍字面量）。
STAGE_TEXTS = {
    "retrieving": "正在检索知识库…",
    "grading": "正在判断依据是否充分…",
    "generating": "正在生成回答…",
}


def stream_events(
    *,
    question: str,
    search_result: SearchResult,
    history: Sequence[ChatHistoryItem],
    provider: LlmProvider,
    session_id: str | None,
    message_id: str,
    trace_id: str,
    temperature: float | None = None,
    top_k: int = 5,
) -> Iterator[tuple[str, dict[str, Any]]]:
    """产出一次回答的完整事件序列。

    调用方（`api/chat.py`）**必须已经**保证：请求合法、检索已做完、
    `provider.configured` 为真（否则在开流前就 503 了）。这里不再重复检查 ——
    重复检查会让"到底哪一层负责"变模糊，而这一层的失败已经无法变成状态码了。
    """
    started = time.perf_counter()

    # `sessionId` 允许为 None：Java 总是先建好会话再调这里（§3.6.5"不传则新建会话"
    # 是 Java 对浏览器的语义），所以正常情况下它一定有值；直连 kb-ai 调试时会是 null。
    # **kb-ai 不造 sessionId** —— 会话是 Java 的表，造一个出来只会变成幽灵会话。
    yield "start", {"sessionId": session_id, "messageId": message_id, "traceId": trace_id}

    yield "stage", {"stage": "retrieving", "text": STAGE_TEXTS["retrieving"]}
    yield "retrieval", {
        "segments": [_retrieval_item(segment) for segment in search_result.segments]
    }

    if not search_result.segments:
        # ---- 拒答路径：完全确定性，不需要模型 ----
        yield "stage", {"stage": "grading", "text": STAGE_TEXTS["grading"]}
        yield "delta", {"text": NO_CONTEXT_TEXT}
        yield "done", {
            "messageId": message_id,
            "latencyMs": _elapsed_ms(started),
            "rejected": True,
            # §3.6.5 的拒答示例写的是 `reason:"no_context"`，
            # 正文里又补了一句"同时 done 携带 code=40003"。
            # 两个都发：前端按 `rejected` 展示，Java 按 `code` 计拒答率。
            "reason": "no_context",
            "code": NO_CONTEXT_CODE,
        }
        logger.info(
            "chat 拒答（未召回任何片段）traceId=%s 候选=%d mode=%s",
            trace_id, search_result.candidates, search_result.mode,
        )
        return

    # ---- 生成路径：需要模型 ----
    yield "stage", {"stage": "generating", "text": STAGE_TEXTS["generating"]}

    buffered: list[str] = []
    try:
        for chunk in provider.stream_answer(
            question=question,
            segments=search_result.segments,
            history=history,
            temperature=temperature,
        ):
            if not chunk:
                continue
            buffered.append(chunk)
            yield "delta", {"text": chunk}
    except ApiError as exc:
        # 出站失败已经带好了语义（超时 / 上游错），这里只把它翻成 §3.6.5 的码。
        # **保留已输出的内容**：前端拿到 error 事件后不清理气泡（§3.6.5 写明"保留已输出内容"）。
        yield "error", {"code": _code_for(exc), "message": exc.message}
        logger.warning(
            "chat 生成中途失败 traceId=%s upstreamStatus=%d error=%s 已输出=%d 段",
            trace_id, exc.status_code, exc.error, len(buffered),
        )
        return
    except Exception:
        # 未预期的异常：堆栈进日志（靠 traceId 串），给前端的只有一句话。
        logger.exception("chat 生成中途未预期异常 traceId=%s", trace_id)
        yield "error", {
            "code": UPSTREAM_UNAVAILABLE_CODE,
            "message": "答案生成失败，请稍后重试",
        }
        return

    # 引用在 delta **之后**发（§3.6.5 写明理由：编号要等生成完才确定）。
    answer = "".join(buffered)
    citations = _citations(answer, search_result.segments)
    yield "citation", {"citations": citations}
    yield "done", {
        "messageId": message_id,
        "latencyMs": _elapsed_ms(started),
        "rejected": False,
        "finishReason": "stop",
    }
    logger.info(
        "chat 生成完成 traceId=%s 候选=%d 命中=%d 引用=%d 答案=%d 字 costMs=%d",
        trace_id, search_result.candidates, len(search_result.segments),
        len(citations), len(answer), _elapsed_ms(started),
    )


# ------------------------------------------------------------------ 事件 payload 的投影

def _retrieval_item(segment: Segment) -> dict[str, Any]:
    """`retrieval` 事件的片段结构（§3.6.5）。

    【为什么这里要显式挑字段，而不是把 `Segment` 整个丢出去】
    §3.6.5 给的结构是 `{segmentId, docId, docTitle, headingPath, pageNo, score}` ——
    **没有 `content`**。而 `/ai/retrieve` 的 `Segment` 是带正文的（调试页要看原文）。
    直接把 `Segment` 序列化过去，等于每次问答都把每段切片正文塞进 SSE 流：
    流量大一截，而且把"检索命中什么"和"答案依据什么"这两件事混成一件 ——
    前端拿到的正文永远是**切片全文**，而真正被引用的是其中一小段。
    所以这里逐字段投影，多一个字段都要有理由。
    """
    return {
        "segmentId": segment.segmentId,
        "docId": segment.docId,
        "docTitle": segment.docTitle,
        "headingPath": segment.headingPath,
        "pageNo": segment.pageNo,
        "score": segment.score,
    }


def _citations(answer: str, segments: Sequence[Segment]) -> list[dict[str, Any]]:
    """从答案里解析 `[n]` 标记，翻成引用列表。

    **只列答案真正引用到的**（按标记出现顺序去重）：
    把 5 个召回片段全列成引用，会让"答案到底依据了哪一条"这件事消失；
    而引用列表的用途恰恰是让人去核对答案有没有编。

    越界的编号（`[9]` 但只召回了 5 条）**安静丢弃** —— 模型偶尔会编编号，
    为它抛错会把一次可用的回答变成失败，而少一条引用只是少一个跳转。
    """
    order: list[int] = []
    for marker in _CITATION_MARKER.finditer(answer):
        index = int(marker.group(1))
        if 1 <= index <= len(segments) and index not in order:
            order.append(index)

    citations = []
    for index in order:
        segment = segments[index - 1]
        content = segment.content or ""
        citations.append(
            {
                "index": index,
                "docId": segment.docId,
                "docTitle": segment.docTitle,
                "headingPath": segment.headingPath,
                "pageNo": segment.pageNo,
                "segmentId": segment.segmentId,
                "snippet": content[:SNIPPET_MAX_CHARS],
            }
        )
    return citations


def fallback_message_id() -> str:
    """Java 没传 `messageId` 时 kb-ai 自己造一个。

    形态是 **19 位十进制**：这样万一 Java 拿它去写 `BIGINT` 列不会炸。
    但它**不在 Java 的雪花 ID 空间里** —— 时间戳左移的位数、workerId 的编码都不同，
    所以它只适合"直连 kb-ai 调试"，不该被 Java 当成主键落库。
    调用方在用它之前会记一条 WARNING（见 `api/chat.py`），让"契约缺一条通道"这件事可见。
    """
    return f"{int(time.time() * 1000)}{random.randint(0, 999_999):06d}"


def _code_for(exc: ApiError) -> int:
    """把出站失败翻成 §3.6.5 的 `error.code`。

    `504` 是"等到超时"那条路（`AiClient` 侧对应读超时），映射成 `40001`；
    其余（连不上、上游 5xx、上游 429）都是 `40002 知识库服务暂不可用`。
    """
    return UPSTREAM_TIMEOUT_CODE if exc.status_code == 504 else UPSTREAM_UNAVAILABLE_CODE


def _elapsed_ms(started: float) -> int:
    return int((time.perf_counter() - started) * 1000)
