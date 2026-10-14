package com.itwangkai.kb.ai.dto;

import lombok.Data;

/** 一条历史消息（{@code /ai/chat} 的 {@code history} 元素）。 */
@Data
public class AiChatMessage {

    /** {@code user} / {@code assistant}。 */
    private String role;

    private String content;
}
