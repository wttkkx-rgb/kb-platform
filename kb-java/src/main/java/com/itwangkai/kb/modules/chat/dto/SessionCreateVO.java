package com.itwangkai.kb.modules.chat.dto;

/**
 * 新建会话的响应（文档 §3.6.1 的 {@code data}）。
 *
 * @param sessionId 新会话 ID
 * @param title     生效的标题（回显默认值，免得前端自己拼「新会话」）
 * @param createdAt 创建时间，ISO-8601 带时区
 */
public record SessionCreateVO(String sessionId, String title, String createdAt) {
}
