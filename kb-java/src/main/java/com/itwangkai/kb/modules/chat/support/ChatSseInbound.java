package com.itwangkai.kb.modules.chat.support;

import com.itwangkai.kb.modules.chat.dto.CitationVO;

import java.util.List;

/**
 * 从 Python 的 SSE 流里<b>读回来</b>的那几个 payload 结构（§3.6.5）。
 *
 * <p>与 {@link ChatSseWriter} 的"写"方向对应：写是我们产出事件，读是解析 Python 发来的事件。
 * 两者必须对得上 —— 对不上的表现是"前端看到正常回答、库里却是空的"，不是报错。
 *
 * <p><b>为什么用强类型 record 而不是 {@code JsonNode}</b>：这几个结构的字段由 §3.6.5 定死，
 * Java 是契约所有者；强类型让"Python 改了字段名"在反序列化时就暴露（而不是安静地变成 null）。
 * 未知字段被忽略（Jackson 默认行为由 Boot 放开），这是刻意的：Python 往 payload 里加字段
 * 不该让整条流失败。
 */
public final class ChatSseInbound {

    /** {@code delta}：答案增量 */
    public record Delta(String text) {
    }

    /**
     * {@code retrieval}：召回片段。**这份结构刻意没有 {@code content}**（§3.6.5），
     * 所以它拿不到正文 —— 我们也不需要正文，只要知道"召回了没有、召回了哪些、最高分多少"。
     */
    public record RetrievalBox(List<Item> segments) {

        /** 一个召回片段的元数据（§3.6.5 的字段子集） */
        public record Item(String segmentId, String docId, String docTitle,
                           String headingPath, Integer pageNo, Double score) {
        }
    }

    /** {@code citation}：引用列表（在 delta 之后发） */
    public record CitationBox(List<CitationVO> citations) {
    }

    /**
     * {@code done}：正常结束带 {@code finishReason}，拒答带 {@code reason} + {@code code}。
     *
     * <p>字段全部用包装类型：两条路径本来就各缺一半字段，用基本类型会因缺字段反序列化失败 ——
     * 而那是"正常形态之一"，不是异常。
     */
    public record Done(String messageId, Long latencyMs, Boolean rejected,
                       String reason, Integer code, String finishReason) {
    }

    /** {@code error}：错误结束 */
    public record ErrorFrame(Integer code, String message) {
    }

    private ChatSseInbound() {
    }
}
