package com.itwangkai.kb.modules.chat.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.common.util.TimeFormat;
import com.itwangkai.kb.modules.chat.convert.ChatConverter;
import com.itwangkai.kb.modules.chat.convert.ChatJsonCodec;
import com.itwangkai.kb.modules.chat.dto.ChatMessageRow;
import com.itwangkai.kb.modules.chat.dto.ChatQuery;
import com.itwangkai.kb.modules.chat.dto.ChatSessionRow;
import com.itwangkai.kb.modules.chat.dto.MessageVO;
import com.itwangkai.kb.modules.chat.dto.SessionCreateReq;
import com.itwangkai.kb.modules.chat.dto.SessionCreateVO;
import com.itwangkai.kb.modules.chat.dto.SessionVO;
import com.itwangkai.kb.modules.chat.entity.ChatMessage;
import com.itwangkai.kb.modules.chat.entity.ChatSession;
import com.itwangkai.kb.modules.chat.mapper.ChatMessageMapper;
import com.itwangkai.kb.modules.chat.mapper.ChatSessionMapper;
import com.itwangkai.kb.modules.chat.service.ChatSessionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 会话服务实现（文档 §3.6.1 ~ §3.6.4）。
 *
 * <p>四条业务规则，都是"看起来显然、写错却很难发现"的那一类：
 *
 * <p><b>1. 列表不带任何过滤参数</b>：§3.6.2 的 Query 只有 {@code pageNum}/{@code pageSize}，
 * 归属条件由服务端从登录态取（{@code user_id = 当前用户}）。不提供"按 userId 查别人的会话"
 * 的入口 —— 那种参数一旦存在，调用方（包括未来的某个内部接口）迟早会传错一个值，
 * 而它的后果是直接泄漏别人的对话。
 *
 * <p><b>2. 归属校验是两段，不是一个 null 判断</b>：查不到 → {@code 10004}，
 * 查得到但不是自己 → {@code 10003}。合成一步就会把两种完全不同的情况
 * （ID 打错了 / 拿了别人的 ID）压成同一个响应。
 *
 * <p><b>3. 删除先删消息再删会话</b>，与 {@code KbServiceImpl#delete}、
 * {@code DocServiceImpl#delete} 同一个顺序、同一个理由：中途失败时留下的是
 * "会话在、消息没了"，重跑一次就能收敛；反过来留下"消息在、会话没了"，
 * 那些消息永远不会再被任何查询引用到，却实实在在占着库。
 *
 * <p><b>4. {@code createdAt} 从库里读回来，不用 Java 的时间</b>。插入时实体上那个字段是
 * {@code null}（DDL 的 {@code DEFAULT CURRENT_TIMESTAMP(3)} 负责填），所以要么在 Java 里
 * 也写一次时间（就有了两个时间源，而且 DATETIME(3) 会截毫秒）、要么回读一次。
 * 回读的额外代价是一次主键查询，换来的是"响应里那个时间和库里那一行严格一致"。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatSessionServiceImpl implements ChatSessionService {

    /**
     * 问答自建会话的标题预览长度：首问前 20 个字。
     * 与前端 ChatView 的 {@code q.slice(0, 20)} 同口径（两个值改了其中一个必须改另一个）。
     */
    static final int TITLE_PREVIEW_LENGTH = 20;

    private final ChatSessionMapper chatSessionMapper;
    private final ChatMessageMapper chatMessageMapper;
    private final ChatJsonCodec jsonCodec;

    @Override
    public SessionCreateVO create(SessionCreateReq req) {
        LoginUser current = UserContext.require();

        ChatSession session = new ChatSession();
        session.setUserId(current.id());
        session.setTitle(resolveTitle(req.getTitle()));
        session.setKbIds(jsonCodec.writeStringArray(normalizeKbIds(req.getKbIds())));
        chatSessionMapper.insert(session);

        // 回读一次是为了拿数据库填的 createdAt（见类注释第 4 条）。
        // saved 为 null 只可能是"刚插进去的行读不回来"，那是更严重的问题，
        // 但这里不抛异常——把已经成功的创建回滚成失败，对用户毫无帮助。
        ChatSession saved = chatSessionMapper.selectById(session.getId());
        if (saved == null) {
            log.warn("会话刚创建就查不回来，按内存实体回显 sessionId={}", session.getId());
            saved = session;
        }
        log.info("创建会话 sessionId={} userId={} 限定库={} 标题={}",
                saved.getId(), current.id(), saved.getKbIds(), saved.getTitle());
        return new SessionCreateVO(ChatConverter.str(saved.getId()), saved.getTitle(),
                TimeFormat.iso(saved.getCreatedAt()));
    }

    @Override
    public PageResult<SessionVO> page(ChatQuery query) {
        LoginUser current = UserContext.require();
        int pageNum = query.getPageNum();
        int pageSize = query.getPageSize();

        long total = chatSessionMapper.countByUser(current.id());
        if (total == 0) {
            // 不要少这个短路：一个从没用过问答的新用户，每次打开页面都会多打一条
            // 注定返回 0 行的 LIMIT/OFFSET 查询。与 KbServiceImpl#page 同一条规矩。
            return PageResult.empty(pageNum, pageSize);
        }
        List<ChatSessionRow> rows = chatSessionMapper.selectPage(
                current.id(), pageSize, (pageNum - 1) * pageSize);
        return PageResult.of(rows.stream().map(ChatConverter::toSessionVO).toList(),
                total, pageNum, pageSize);
    }

    @Override
    public List<MessageVO> messages(Long sessionId) {
        LoginUser current = UserContext.require();
        ChatSession session = loadOwned(current, sessionId);

        List<ChatMessageRow> rows = chatMessageMapper.selectBySession(session.getId());
        return rows.stream()
                .map(row -> ChatConverter.toMessageVO(
                        row, jsonCodec.readCitations(row.getCitations(), row.getId())))
                .toList();
    }

    @Override
    @Transactional
    public void delete(Long sessionId) {
        LoginUser current = UserContext.require();
        loadOwned(current, sessionId);

        // 消息先走。MyBatis-Plus 的逻辑删除会生成 UPDATE ... SET deleted = 1，
        // 并且**不会**带上 updated_at（chat_message 这张表根本没有那一列）。
        int messages = chatMessageMapper.delete(
                new LambdaQueryWrapper<ChatMessage>().eq(ChatMessage::getSessionId, sessionId));
        // 会话本行同理：逻辑删除的语句里没有 updated_at，所以 chat_session 的
        // ON UPDATE CURRENT_TIMESTAMP(3) 是真的会动的（真库上由 chat_api.py 验）。
        chatSessionMapper.deleteById(sessionId);

        log.info("删除会话 sessionId={} 连带软删消息 {} 条 操作者={}", sessionId, messages, current.id());
    }

    @Override
    public ChatSession requireOwned(Long sessionId) {
        return loadOwned(UserContext.require(), sessionId);
    }

    @Override
    public ChatSession createForChat(List<String> kbIds, String question) {
        LoginUser current = UserContext.require();

        ChatSession session = new ChatSession();
        session.setUserId(current.id());
        // 标题 = 首问前 20 字（2026-10-24 定）：会话列表要能一眼认出每个会话，
        // 而不是一排「新会话」。详见 titleFromQuestion。
        session.setTitle(titleFromQuestion(question));
        session.setKbIds(jsonCodec.writeStringArray(normalizeKbIds(kbIds)));
        chatSessionMapper.insert(session);

        // 不回读 createdAt：问答这条路径拿不到它也没关系（响应是 SSE，不是会话 DTO），
        // 少一次主键查询。id 由 MyBatis-Plus 的雪花生成器在 insert 时回填。
        log.info("问答新建会话 sessionId={} userId={} title={} 限定库={}",
                session.getId(), current.id(), session.getTitle(), session.getKbIds());
        return session;
    }

    /**
     * 问答自建会话的标题：首问前 {@value #TITLE_PREVIEW_LENGTH} 个字。
     *
     * <p><b>与前端 ChatView 的 {@code q.slice(0, 20)} 同口径</b>——前端在拿到 start 事件前
     * 先用问题文字顶着标题显示，两边截断长度不一致会出现"列表里和标题栏显示的字数不一样"。
     * 换行/连续空白折叠成单空格（问句跨行时标题不该在中间断行）；空白问题落默认标题。
     */
    private String titleFromQuestion(String question) {
        String compact = question == null ? "" : question.replaceAll("\\s+", " ").trim();
        if (compact.isEmpty()) {
            return ChatSession.DEFAULT_TITLE;
        }
        return compact.length() > TITLE_PREVIEW_LENGTH
                ? compact.substring(0, TITLE_PREVIEW_LENGTH) : compact;
    }

    /**
     * 取会话并验归属。
     *
     * <p>{@code selectById} 会带 {@code deleted = 0}（MyBatis-Plus 的逻辑删除），
     * 所以"已删的会话"在这里等同于"不存在" —— 这正是想要的：软删之后拿旧 ID 来问，
     * 应当得到 10004，而不是"存在但你没权"。
     */
    private ChatSession loadOwned(LoginUser current, Long sessionId) {
        ChatSession session = chatSessionMapper.selectById(sessionId);
        if (session == null) {
            throw new BizException(ResultCode.NOT_FOUND, "会话不存在：" + sessionId);
        }
        if (!Objects.equals(session.getUserId(), current.id())) {
            throw new BizException(ResultCode.FORBIDDEN, "无权访问该会话：" + sessionId);
        }
        return session;
    }

    /**
     * 标题归一化：空白 → 默认值「新会话」；超长 → 10001。
     *
     * <p><b>长度上限在 {@code SessionCreateReq} 的 {@code @Size} 里已经有一份</b>，
     * 这里是第二份，刻意的：注解只能写数字字面量（{@code @Size(max = 128)}），
     * 而 128 这个值同时受 DDL 的 {@code VARCHAR(128)} 约束、也该跟着实体常量走。
     * 校验拦不住"Service 被别的路径直接调用"（比如将来的批量导入），
     * 而写超长值的后果是 MySQL 严格模式直接报错、非严格模式静默截断半个标题。
     * 两处不一致时以这里为准（它才是真源，注解只是提前拒绝）。
     */
    private String resolveTitle(String raw) {
        String value = StringUtils.hasText(raw) ? raw.trim() : null;
        if (value == null) {
            return ChatSession.DEFAULT_TITLE;
        }
        if (value.length() > ChatSession.TITLE_MAX_LENGTH) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "title 不能超过 " + ChatSession.TITLE_MAX_LENGTH + " 个字符");
        }
        return value;
    }

    /**
     * {@code kbIds} 归一化：逐个解析成雪花号、去重、保持原顺序。
     *
     * <p>解析（而不是原样存）是为了让"格式不对"在这一步就落到 {@code 10001}，
     * 而不是等到提问那一刻才发现这串 ID 根本没法用 —— 那时候用户早忘了自己建过这个会话。
     * 顺带把 {@code "09002"} 这类带前导零、或超长数字串统一成规范形式，
     * 免得同一组库因为写法不同在库里留下两串等价但不相等的文本。
     */
    private List<String> normalizeKbIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>(raw.size());
        for (String item : raw) {
            String text = String.valueOf(IdUtils.parseLong(item, "知识库 ID"));
            if (!normalized.contains(text)) {
                normalized.add(text);
            }
        }
        return normalized;
    }
}
