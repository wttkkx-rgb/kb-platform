package com.itwangkai.kb.modules.chat.dto;

import java.util.List;

/**
 * 一条历史消息（文档 §3.6.3 的 {@code data[]} 元素）。
 *
 * <p><b>字段名是 {@code messageId}</b>，跟 §3.6.3 的字段表一致。
 *
 * @param messageId 消息 ID。<b>与 §3.6.5 SSE 里 {@code start}/{@code done} 事件的
 *                  {@code messageId} 是同一个值</b>（都是 {@code chat_message.id}），
 *                  所以前端"先建占位气泡、流结束后回填"这条路能走通
 * @param role      {@code user} / {@code assistant}
 * @param content   Markdown 正文
 * @param citations 引用列表；user 消息为 {@code null}。数组元素见 {@link CitationVO}
 * @param latencyMs 该轮端到端耗时（仅 assistant）
 * @param rejected  是否拒答（仅 assistant 有意义；user 消息恒 false）
 * @param createdAt 时间，ISO-8601 带时区
 */
public record MessageVO(String messageId,
                        String role,
                        String content,
                        List<CitationVO> citations,
                        Integer latencyMs,
                        boolean rejected,
                        String createdAt) {
}
