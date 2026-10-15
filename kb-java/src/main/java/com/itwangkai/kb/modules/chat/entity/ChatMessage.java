package com.itwangkai.kb.modules.chat.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话消息表 {@code chat_message}（V1 第 8 张表，对应接口 {@code /api/chat/sessions/{id}/messages}）。
 *
 * <p><b>user 消息也入库</b>（§6 的建表说明：否则历史会话只有半边）。正文是 Markdown，
 * 真实表用 {@code MEDIUMTEXT}(16MB)。
 *
 * <p><b>SSE 里那两个 ID 就是这一列</b>：§3.6.5 的 {@code start} / {@code done} 事件
 * 携带的 {@code messageId} 即本表 {@code id}。也就是说 assistant 那条消息的 ID 由 Java 生成、
 * 在流开始前就要定下来（前端用它建占位气泡），而不是等 Python 回传。
 *
 * <p><b>本表没有 {@code updated_at}</b>（V1 里就没有）。别顺手补一个：
 * 消息一旦写入就不改内容，只有逻辑删除会动它，加时间戳列没有用途。
 */
@Data
@TableName("chat_message")
public class ChatMessage {

    /** 角色码：用户提问 */
    public static final String ROLE_USER = "user";

    /** 角色码：模型回答 */
    public static final String ROLE_ASSISTANT = "assistant";

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long sessionId;

    /** {@link #ROLE_USER} / {@link #ROLE_ASSISTANT}。真实列名是保留字，DDL 里带反引号 */
    private String role;

    /** Markdown 正文 */
    private String content;

    /**
     * 引用列表，<b>存 JSON 数组文本</b>。元素结构见 §3.6.5
     * （{@code index / docId / docTitle / headingPath / pageNo / segmentId / snippet}）。
     *
     * <p>只有 assistant 消息有；user 消息落 {@code NULL}。
     */
    private String citations;

    /** 该轮端到端耗时（毫秒，含 LLM）。只有 assistant 消息有 */
    private Integer latencyMs;

    /** 是否拒答：1 是 / 0 否。对应业务码 {@code 40003} */
    private Integer rejected;

    private LocalDateTime createdAt;

    private Integer deleted;
}
