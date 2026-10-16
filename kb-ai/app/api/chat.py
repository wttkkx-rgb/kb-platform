"""§4.3 POST /ai/chat —— SSE 流式问答（Java 侧 §3.6.5 透传）。

【这个接口的顺序是刻意的：校验 → 检索 → 检查能力 → 才开流】
`StreamingResponse` 一旦开始发，HTTP 状态码就固定成 200 了，之后任何失败都只能
变成流里的 `error` 事件。而"本服务没有大模型"应该在**状态码**上体现出来：
Java 的 `AiClient` 看到非 2xx 会抛 `BizException`，`AiFallbackHandler` 能据此给浏览器
一个明确的失败 —— 比"200 然后流里说失败了"干净得多。
代价是 `stage: retrieving` 出现在流里时检索其实已经完成（它成了过程提示）。
换来的边界是清晰的：**能力缺失 = 503，而不是一条坏掉的流。** 详见 chat/pipeline.py。

【凭据从哪来（待定项 ⑬ 的方案 A）】
Java 在出站请求头里带 `X-Ai-Api-Key` / `X-Ai-Base-Url` / `X-Ai-Model`。
规则写死在 `_resolve_credential`：**请求头优先、系统级兜底**，
并且"请求头只带了一部分"会记一条 WARNING（那说明 Java 侧漏传了，
而它表现为"回落到了全站默认"，不查日志根本看不出来）。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass
from typing import Iterator, Mapping

from fastapi import APIRouter, Depends, Request
from fastapi.responses import StreamingResponse

from .. import sse, tracing
from ..chat import fallback_message_id, stream_events
from ..config import Settings, get_settings
from ..errors import not_configured
from ..llm import LlmCredential, LlmProvider, build_provider
from ..llm.credentials import SOURCE_REQUEST_HEADER, SOURCE_SYSTEM, from_headers
from ..llm.null_provider import not_configured_message
from ..retrieval import dedupe, search
from ..schemas import ChatReq

logger = logging.getLogger(__name__)

router = APIRouter()

#: §3.6.5：问答默认 `topK` 5（检索调试接口 §3.6.6 才是 10）。
#: 这是**接口自己的**默认值，所以留在这一层，不塞进 `retrieval.search()`。
DEFAULT_TOP_K = 5


@dataclass(frozen=True)
class LlmBinding:
    """一次请求要用的「provider + 它是用哪份凭据建的」。

    为什么不只返回 provider：503 的文案需要说清"本次请求带了什么凭据"
    （是没带、还是带了但缺实现），而只有凭据对象知道这些。
    把两者绑在一起，测试里替换其中一个就等于替换掉整个装配 —— 正是我们要的接缝。
    """

    provider: LlmProvider
    credential: LlmCredential


def _resolve_credential(settings: Settings, headers: Mapping[str, str]) -> LlmCredential:
    """请求头优先，系统级兜底。**这是 ⑬ 里"谁优先"那一条的落点。**"""
    from_request = from_headers(headers)
    if from_request.configured:
        # 用户自己选的那把比全站默认更该生效
        return from_request
    if settings.llm_provider != "none":
        if from_request.source == SOURCE_REQUEST_HEADER:
            # 只带了一部分头：这是调用方的 bug。**不能安静地混用**
            # （用户的 Key + 系统级的 base_url 会得到一个没人能解释的失败），
            # 所以整体回落到系统级，并留下这条 WARNING。
            logger.warning(
                "请求带了不完整的 X-Ai-* 头（%s），整体回落系统级 LLM 配置 —— "
                "请检查 Java 侧是否漏传了 base-url / model",
                from_request.masked(),
            )
        return LlmCredential(
            api_key=settings.llm_api_key,
            base_url=settings.llm_base_url,
            model=settings.llm_model,
            source=SOURCE_SYSTEM,
        )
    # 系统级也没配：把请求头那份原样返回（哪怕是残缺的），
    # 让 503 的消息能如实说出"本次请求带了什么"。
    return from_request


def get_llm_binding(request: Request, settings: Settings = Depends(get_settings)) -> LlmBinding:
    """依赖注入点。测试用 `app.dependency_overrides` 换成桩 provider 来验生成路径。"""
    credential = _resolve_credential(settings, request.headers)
    return LlmBinding(provider=build_provider(settings, credential), credential=credential)


@router.post("/chat")
def chat(
    req: ChatReq,
    request: Request,
    settings: Settings = Depends(get_settings),
    binding: LlmBinding = Depends(get_llm_binding),
) -> StreamingResponse:
    # ---- 1. 检索（在开流前：失败才能变成状态码）----
    search_result = search(
        settings,
        question=req.question,
        top_k=req.topK or DEFAULT_TOP_K,
        dept_ids=dedupe(req.deptIds),
        kb_ids=dedupe(req.kbIds),
        mode=req.retrievalMode,
        enable_rerank=bool(req.enableRerank),
    )

    # ---- 2. 能力检查（同样在开流前）----
    # 只在"确实要生成"时才拦：一个片段都没召回时走的是拒答路径，那不需要模型。
    # 这样拒答这条**完全确定性**的路径在没接模型的当下也能真跑通、真验收。
    if search_result.segments and not binding.provider.configured:
        raise not_configured(
            not_configured_message(binding.credential, settings.llm_provider),
            error="llm_not_configured",
        )

    # ---- 3. messageId：Java 没传就自己造一个，并把"契约缺一条通道"这件事记下来 ----
    message_id = req.messageId
    if not message_id:
        message_id = fallback_message_id()
        logger.warning(
            "请求未带 messageId，kb-ai 只能自己生成一个（%s）。"
            "它**不在 Java 的雪花 ID 空间里**，Java 不应当拿它落库 —— "
            "§3.6.5 的 start 事件需要 messageId，但 §4.3 没给下来的通道（待定项 ⑭）",
            message_id,
        )

    trace_id = tracing.current() or "-"
    logger.info(
        "chat 开始 traceId=%s mode=%s topK=%d 候选=%d 命中=%d 历史=%d 模型=%s",
        trace_id, search_result.mode, req.topK or DEFAULT_TOP_K,
        search_result.candidates, len(search_result.segments), len(req.history),
        binding.provider.name,
    )

    events = stream_events(
        question=req.question,
        search_result=search_result,
        history=req.history,
        provider=binding.provider,
        session_id=req.sessionId,
        message_id=message_id,
        trace_id=trace_id,
        temperature=req.temperature,
        top_k=req.topK or DEFAULT_TOP_K,
    )
    return StreamingResponse(
        _sse_stream(events, trace_id),
        media_type=sse.SSE_MEDIA_TYPE,
        headers=sse.sse_headers(),
    )


def _sse_stream(
    events: Iterator[tuple[str, dict]], trace_id: str
) -> Iterator[str]:
    """把事件序列帧化后逐个吐出，**并负责在流内重新绑定 traceId**。

    【为什么必须自己 bind，而且是"每一轮"都 bind】
    `StreamingResponse` 拿到的这个**同步**生成器会被交给线程池逐块推进 ——
    每次 `next()` 是一次独立的线程池调用，各自拿到"当前上下文的一份副本"。
    也就是说 `contextvars` 的绑定**不跨 `next()` 保留**：在第一轮里 bind 的值，
    到第二轮推进时已经不见了，流式生成这一大段的日志前缀会全变成 `[-]`。
    （排查"某次问答为什么慢"时，能定位的只有检索那一段，最慢的一段反而没有身份。
    `ingest/service.py` 的后台任务踩的是同一个坑，见 LESSONS 76。）

    我原本写成"在生成器开头 bind 一次、`finally` 里 reset"，**实测直接崩**：

        ValueError: <Token ...> was created in a different Context

    —— 因为 Token 只能在与创建它的**同一个** Context 里 reset。
    所以绑定、推进、解绑这三步必须落在同一轮 `next()` 里（下面就是这样写的）。
    这条不是推演出来的，是跑出来的一条红用例（tests/test_chat_api.py 的
    `test_trace_id_is_bound_inside_the_stream`）。

    绑定范围只覆盖这一轮（`contextvars` 每轮一份副本），所以不会把 traceId 漏给别的请求。
    """
    iterator = iter(events)
    while True:
        token = tracing.bind(trace_id)
        try:
            try:
                name, payload = next(iterator)
            except StopIteration:
                return
            chunk = sse.frame(name, payload)
        finally:
            tracing.unbind(token)
        yield chunk
