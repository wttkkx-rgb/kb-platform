package com.itwangkai.kb.modules.chat.support;

/**
 * §3.6.5 SSE 事件契约里的<b>字符串常量</b>，两侧（Java 产出 / Python 产出）必须逐字一致。
 *
 * <p><b>为什么这些字面量必须集中一处</b>：{@code /api/ai/chat} 的流有两个产出方 ——
 * Python 的 {@code kb-ai}（正常链路）与 Java 自己（可见范围为空时的短路，见
 * {@link ChatSseWriter#writePreFlightRejection}）。事件名或文案写错一个字母，
 * 表现是"前端某个分支永远不触发"，而<b>不会有任何报错</b>：
 * 流照样是合法的 SSE，只是 event 名没人认识。
 *
 * <p>{@link #NO_CONTEXT_CODE} 更是不能改：统计看板（§3.3.6）的 {@code rejectRate}
 * 就是拿它算的，改错了不报错、只让那个指标静默变成 0。
 */
public final class SseEvents {

    /** 流开始。{@code {sessionId, messageId, traceId}} —— 前端用它建占位气泡 */
    public static final String START = "start";

    /** 过程提示。{@code {stage, text}}。**可选**，纯展示用 */
    public static final String STAGE = "stage";

    /** 召回片段。{@code {segments: [...]}}。**刻意不带 content**，见 §3.6.5 */
    public static final String RETRIEVAL = "retrieval";

    /** 答案增量。{@code {text}} */
    public static final String DELTA = "delta";

    /** 引用列表。**在 delta 之后发**（编号要等生成完才确定） */
    public static final String CITATION = "citation";

    /** 正常/拒答结束。正常带 {@code finishReason}，拒答带 {@code reason} + {@code code} */
    public static final String DONE = "done";

    /** 错误结束。前端提示并**保留已输出内容** */
    public static final String ERROR = "error";

    /**
     * 拒答的业务码 {@code 40003 AI_NO_CONTEXT}。**这不是故障，是正常业务语义** ——
     * 前端应展示文案而不是弹报错。
     */
    public static final int NO_CONTEXT_CODE = 40003;

    /** 拒答时给用户看的那句话。与 {@code ResultCode.AI_NO_CONTEXT} 的文案、以及 Python 的
     *  {@code NO_CONTEXT_TEXT} 必须是同一句 */
    public static final String NO_CONTEXT_TEXT = "未找到相关依据";

    /** 拒答 {@code done} 里的原因标记，§3.6.5 的示例写的就是这个值 */
    public static final String REASON_NO_CONTEXT = "no_context";

    private SseEvents() {
    }
}
