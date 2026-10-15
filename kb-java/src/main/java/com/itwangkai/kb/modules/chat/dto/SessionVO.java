package com.itwangkai.kb.modules.chat.dto;

/**
 * 会话列表项（文档 §3.6.2 的 {@code data.list[]}）。
 *
 * <p><b>字段名是 {@code sessionId} 而不是 {@code id}</b>：§3.6.2 的字段表就是这么写的。
 * 跟着文档走，前端不用记"这个接口的 ID 叫什么"。
 *
 * @param sessionId     会话 ID
 * @param title         标题
 * @param messageCount  消息条数，<b>现算</b>（表里没有这一列），含 user 与 assistant
 * @param lastMessageAt 最后一条消息时间；<b>允许为 null</b>（刚建、还没提问的会话）。
 *                      注意列表的排序用的是 {@code COALESCE(lastMessageAt, createdAt)}，
 *                      所以空会话不会因为它是 null 就被沉到最底部 —— 这个字段如实回传，
 *                      不拿 createdAt 去顶替它（前端显示「还没有消息」才对）
 * @param createdAt     创建时间，ISO-8601 带时区
 */
public record SessionVO(String sessionId,
                        String title,
                        long messageCount,
                        String lastMessageAt,
                        String createdAt) {
}
