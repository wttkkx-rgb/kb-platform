package com.itwangkai.kb.modules.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.chat.dto.ChatMessageRow;
import com.itwangkai.kb.modules.chat.entity.ChatMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 会话消息 Mapper（{@code chat_message}）。
 *
 * <p>写路径现在只有"整会话逻辑删除"（§3.6.4），走 MyBatis-Plus 的
 * {@code delete(wrapper)}；真正的消息写入（§3.6.5 的 SSE 落库）还没实现，
 * 见 {@code ChatProxyService} 的类注释。
 */
@Mapper
public interface ChatMessageMapper extends BaseMapper<ChatMessage> {

    /**
     * 取某个会话的全部消息，<b>按时间正序</b>。
     *
     * <p>{@code §3.6.3} 没有分页参数（响应就是一个消息数组），所以这里不加 limit。
     * 真要长会话撑不住的时候，那是"改接口加分页"的问题，不是"悄悄截断"能解决的 ——
     * 后端自己截了，前端只会看到一段残缺的对话。
     *
     * <p>走 {@code idx_session_created (session_id, created_at)}。末尾 {@code id ASC}
     * 是同一毫秒内的兜底排序（同 {@code ChatSessionMapper#selectPage} 的理由，方向相反而已：
     * 这里是正序）。
     *
     * <p><b>{@code deleted = 0} 必须显式写</b>：MyBatis-Plus 的逻辑删除只对它自己生成的语句生效，
     * XML 里的 SQL 是原样下发的。漏了它，删掉的会话翻开还是一整段对话。
     *
     * @param sessionId 会话 ID。<b>调用方必须先验归属</b>（本方法不判权限）
     */
    List<ChatMessageRow> selectBySession(@Param("sessionId") Long sessionId);
}
