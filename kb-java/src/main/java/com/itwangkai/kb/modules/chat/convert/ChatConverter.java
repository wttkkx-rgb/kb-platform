package com.itwangkai.kb.modules.chat.convert;

import com.itwangkai.kb.common.util.TimeFormat;
import com.itwangkai.kb.modules.chat.dto.ChatMessageRow;
import com.itwangkai.kb.modules.chat.dto.ChatSessionRow;
import com.itwangkai.kb.modules.chat.dto.CitationVO;
import com.itwangkai.kb.modules.chat.dto.MessageVO;
import com.itwangkai.kb.modules.chat.dto.SessionVO;

import java.util.List;

/**
 * 会话 / 消息的行 → 出参。与 {@code KbConverter} / {@code DocConverter} 同一套做法（手写、不用 MapStruct）。
 *
 * <p><b>它只做纯转换</b>：不查库、不碰 {@code ObjectMapper}。JSON 的编解码在
 * {@link ChatJsonCodec} 里，因为那件事需要一个会被注入的组件，而转换器是静态的
 * —— {@code DocConverter} 把"上传人叫什么"留给调用方传进来，是同一个取舍：
 * 能让转换器保持纯函数，就别让它手里多一个依赖。
 *
 * @param citations 已经反序列化好的引用列表（null = 这条消息没有引用）
 */
public final class ChatConverter {

    private ChatConverter() {
    }

    /** 会话行 → 列表项 */
    public static SessionVO toSessionVO(ChatSessionRow row) {
        if (row == null) {
            return null;
        }
        return new SessionVO(
                str(row.getId()),
                row.getTitle(),
                // messageCount 是 COUNT(*) 的结果，理论上不会是 null；这里兜 0 是因为
                // SessionVO 的组件是基本类型 long，拆箱 null 会直接 NPE（不是"显示成 0"）。
                row.getMessageCount() == null ? 0L : row.getMessageCount(),
                TimeFormat.iso(row.getLastMessageAt()),
                TimeFormat.iso(row.getCreatedAt()));
    }

    /** 消息行 → 出参 */
    public static MessageVO toMessageVO(ChatMessageRow row, List<CitationVO> citations) {
        if (row == null) {
            return null;
        }
        // 空列表与 null 在这里都出 null：前端判"有没有引用"用 !citations 就够，
        // 让它同时处理 [] 和 null 只会多一处容易漏的分支。
        // （库里那两态的差别对展示没有意义，见 ChatSession#kbIds 的同款取舍。）
        List<CitationVO> effective = (citations == null || citations.isEmpty()) ? null : citations;
        return new MessageVO(
                str(row.getId()),
                row.getRole(),
                row.getContent(),
                effective,
                row.getLatencyMs(),
                row.getRejected() != null && row.getRejected() != 0,
                TimeFormat.iso(row.getCreatedAt()));
    }

    /** Long ID → String。理由见 {@code DocVO} 的类注释（超出 JS 安全整数范围） */
    public static String str(Long value) {
        return value == null ? null : String.valueOf(value);
    }
}
