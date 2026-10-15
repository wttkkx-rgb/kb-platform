package com.itwangkai.kb.modules.chat.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 历史消息的一行（{@code ChatMessageMapper#selectBySession} 的返回）。
 */
@Data
public class ChatMessageRow {

    private Long id;

    private String role;

    private String content;

    /** 引用列表的 <b>JSON 数组文本</b>，可能为 null（user 消息、或还没生成完） */
    private String citations;

    /** 只有 assistant 消息有 */
    private Integer latencyMs;

    /** {@code TINYINT} 1/0，不会为 null */
    private Integer rejected;

    private LocalDateTime createdAt;
}
