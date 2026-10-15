package com.itwangkai.kb.modules.chat.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话列表的一行（{@code ChatSessionMapper#selectPage} 的返回）。
 *
 * <p>是"数据库行的窄视图"，不是出参 —— 出参是 {@link SessionVO}。
 * 分开的好处：{@code messageCount} 这种现算列可以只出现在行里，
 * 而"时间转 ISO 字符串""null 怎么兜底"这类展示决策只出现在转换器里。
 */
@Data
public class ChatSessionRow {

    private Long id;

    private String title;

    /** 可能为 null：刚建、还没提问的会话 */
    private LocalDateTime lastMessageAt;

    private LocalDateTime createdAt;

    /** 现算的消息条数（表里没有这一列）。COUNT(*) 不会为 null */
    private Long messageCount;
}
