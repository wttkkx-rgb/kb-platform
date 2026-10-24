package com.itwangkai.kb.modules.chat.service;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.modules.chat.dto.ChatQuery;
import com.itwangkai.kb.modules.chat.dto.MessageVO;
import com.itwangkai.kb.modules.chat.dto.SessionCreateReq;
import com.itwangkai.kb.modules.chat.dto.SessionCreateVO;
import com.itwangkai.kb.modules.chat.dto.SessionVO;
import com.itwangkai.kb.modules.chat.entity.ChatSession;

import java.util.List;

/**
 * 会话服务（文档 §3.6.1 ~ §3.6.4）。<b>只碰会话与消息两张表，不调 Python。</b>
 *
 * <p>「问答」那一步（§3.6.5 的 SSE）属于 {@code ChatProxyService} —— 这里的四个接口
 * 是纯 Java 侧的状态管理，一个外部依赖都没有。分开的理由很实际：
 * 会话的增删查（尤其"这条会话是不是我的"）是权限边界，必须能独立测、独立改；
 * 而问答链路会一直跟着 Python 侧变。混在一个 Service 里，改 SSE 事件格式要连带
 * 重跑会话归属那几条断言。
 *
 * <p><b>归属校验的判据是"查得到 + {@code user_id} 是我"</b>，分两步：
 * 查不到 → {@code 10004}；查得到但不是我的 → {@code 10003}（§3.6.3 明确写了这个码）。
 * 合成一步只返 404 会更"安全"（不泄漏"这个 ID 存在"），但 §3.6.3 把 10003 写进了契约，
 * 而且会话 ID 是雪花号、猜不到，泄漏的风险可以忽略。
 */
public interface ChatSessionService {

    /** 新建会话（§3.6.1）。{@code kbIds} 原样落库，权限交集留到提问时做 */
    SessionCreateVO create(SessionCreateReq req);

    /** 会话列表（§3.6.2）。<b>只返回本人的会话</b>，不接受任何过滤参数 */
    PageResult<SessionVO> page(ChatQuery query);

    /**
     * 会话历史消息（§3.6.3），按时间正序，不分页。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 会话不存在 {@code 10004}、
     *         不属于当前用户 {@code 10003}
     */
    List<MessageVO> messages(Long sessionId);

    /**
     * 删除会话（§3.6.4）。软删会话<b>与其全部消息</b>；向量库不受影响（会话不写向量）。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 会话不存在 {@code 10004}、
     *         不属于当前用户 {@code 10003}
     */
    void delete(Long sessionId);

    /**
     * 取会话并验归属。§3.6.3（历史消息）与 §3.6.5（问答）走的是同一条判据，
     * 所以它必须是<b>一个</b>方法 —— 抄第二份的后果是"历史消息接口拦住了、问答接口没拦"，
     * 而那是一条能直接读到别人对话的路径。
     *
     * @return 归属校验通过的会话实体
     * @throws com.itwangkai.kb.common.exception.BizException 会话不存在 {@code 10004}、
     *         不属于当前用户 {@code 10003}
     */
    ChatSession requireOwned(Long sessionId);

    /**
     * 问答时"不传 {@code sessionId} 就新建会话"（§3.6.5 的请求体说明）。
     *
     * <p><b>标题取首问前 20 个字</b>（2026-10-24 定，替代原「新会话」默认值）：
     * 会话列表里每个会话该一眼认出"聊的是什么"，而不是一排同名「新会话」。
     * 换行/连续空白折叠成单空格、超 20 字截断（与前端 ChatView 的 {@code q.slice(0, 20)} 同口径）。
     *
     * @param kbIds    会话限定的知识库，可为 null（= 不限）。这里只做格式归一化，
     *                 权限交集留到提问时做（§3.6.1 明确如此）
     * @param question 首问原文；为空白时落默认标题「新会话」
     */
    ChatSession createForChat(List<String> kbIds, String question);
}
