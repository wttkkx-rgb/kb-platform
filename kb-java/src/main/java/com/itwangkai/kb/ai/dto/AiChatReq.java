package com.itwangkai.kb.ai.dto;

import lombok.Data;

import java.util.List;

/**
 * {@code POST /ai/chat} 的请求体（文档 §4.3）。
 *
 * <p>响应不是 JSON，是 SSE 流 —— Java 侧只做透传，事件定义见文档 §3.6.5。
 *
 * <p>这里<b>没有</b> {@code traceId} 字段：文档 §4.3 的请求字段表里没有它，
 * 追踪靠 {@code X-Trace-Id} 头（§4.4）。{@code /ai/ingest} 那个 body 里的 {@code traceId}
 * 是文档 §4.1 单独列的，属于例外（待定项 ⑦ 要统一的就是这件事）。
 */
@Data
public class AiChatReq {

    private String question;

    /** 不传则新建会话。 */
    private String sessionId;

    /** 历史消息，用于多轮。长度由调用方截断，别把整段会话都塞进来。 */
    private List<AiChatMessage> history;

    /**
     * 可见部门集合，<b>权限过滤全靠它</b>（同 §4.2 的硬性要求）。
     */
    private List<String> deptIds;

    /** 限定检索的知识库，同样要先与用户可见集合求交集。 */
    private List<String> kbIds;

    private Integer topK;

    /** {@code auto} / {@code vector} / {@code hybrid}。 */
    private String retrievalMode;

    private Boolean enableRerank;

    /**
     * 固定 {@code true}。
     *
     * <p>文档 §4.3 的请求字段表里就写着 {@code stream=true}：Java 侧的 SSE 端点
     * 是逐字透传的，没有"一次性拿完整答案"的分支。真想要非流式，
     * 该走的是 {@code /ai/retrieve}（检索调试），而不是把这里改成 false。
     */
    private Boolean stream = Boolean.TRUE;
}
