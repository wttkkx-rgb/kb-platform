package com.itwangkai.kb.modules.chat.service.impl;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.AiCredential;
import com.itwangkai.kb.ai.dto.AiChatMessage;
import com.itwangkai.kb.ai.dto.AiChatReq;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.trace.TraceId;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.chat.convert.ChatJsonCodec;
import com.itwangkai.kb.modules.chat.dto.ChatMessageRow;
import com.itwangkai.kb.modules.chat.dto.ChatReq;
import com.itwangkai.kb.modules.chat.entity.ChatMessage;
import com.itwangkai.kb.modules.chat.entity.ChatSession;
import com.itwangkai.kb.modules.chat.mapper.ChatMessageMapper;
import com.itwangkai.kb.modules.chat.mapper.ChatSessionMapper;
import com.itwangkai.kb.modules.chat.service.ChatSessionService;
import com.itwangkai.kb.modules.chat.service.ChatStreamService;
import com.itwangkai.kb.modules.chat.support.ChatSseTee;
import com.itwangkai.kb.modules.chat.support.ChatSseWriter;
import com.itwangkai.kb.modules.chat.support.RetrievalScope;
import com.itwangkai.kb.modules.chat.support.SseEvents;
import com.itwangkai.kb.modules.chat.support.VisibleScopeResolver;
import com.itwangkai.kb.modules.aiconfig.service.UserAiConfigService;
import com.itwangkai.kb.modules.internal.dto.RetrievalLogReq;
import com.itwangkai.kb.modules.internal.service.RetrievalLogService;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * {@link ChatStreamService} 的实现 —— 一轮问答的完整链路（文档 §3.6.5 + §4.3）。
 *
 * <p><b>本类最要紧的几件事，按顺序</b>：
 * <ol>
 *   <li><b>顺序是刻意的：校验 → 会话 → 可见范围 → 落库 → 开流。</b> 前四步任何一步失败
 *       都还能返回正常的 HTTP 状态码；一旦开始写字节，就只剩流内 {@code error} 一条路了。
 *       所以"能不能在开流前判定"决定了一个失败以什么形式被表达（见接口注释）。</li>
 *   <li><b>assistant 的 {@code messageId} 必须在开流前定下来。</b> §3.6.5 的 {@code start}
 *       事件要带它、前端拿它建占位气泡，而它是 {@code chat_message.id}（雪花）。所以这里
 *       <b>先插一行占位消息</b>，让 MyBatis-Plus 分配 ID，再把它传给 Python（待定项 ⑭ 的答案）。
 *       为什么不自己造：{@code IdType.ASSIGN_ID} 在 MP 3.5.17 里走的是
 *       {@code Sequence.nextId()}（不是同样常见的 {@code IdWorker}），
 *       两者是**不同的雪花实现**（时间戳基准不同）—— 混用等于在同一张表里放两种不同源的 ID，
 *       按 ID 排序会错。让 MP 自己分配是唯一"保证同源"的做法。</li>
 *   <li><b>占位行的代价说清楚</b>：流没跑完（进程被杀）时，库里会留下一行空正文的 assistant
 *       消息。可接受，而且它不是纯负担 —— 组装历史时按"正文为空则跳过"处理，
 *       于是它不会污染下一轮的上下文；用户翻历史时看到的也是"这一轮没答出来"而不是缺失。</li>
 *   <li><b>收尾一定要执行</b>：无论成功、拒答、出站失败还是 IO 中断，都走同一条
 *       {@link #finishTurn} —— 否则占位行永远是空的，而且这一轮不会进检索日志
 *       （§3.3.6 的覆盖率/命中率/拒答率都靠那张表）。</li>
 * </ol>
 *
 * <p><b>没做的一件事</b>（在权威文档 §3.6.5 的落地状态里记着）：
 * 会话标题的自动改写（§3.6.1 说"首轮问答后改写为问题摘要"，改写规则未定）。
 *
 * <p><b>待定项 ⑬ 已落地</b>（2026-10-17，方案 A）：每用户凭据由本类在<b>开流前</b>取出来，
 * 交给 {@code AiClient} 挂到出站请求头上。取凭据的位置是刻意的 —— 见 {@link #chat} 里的注释。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatStreamServiceImpl implements ChatStreamService {

    /** §3.6.5：问答默认召回 5 条（检索调试是 10，别抄错） */
    private static final int TOP_K_DEFAULT = 5;

    /** {@code retrievalMode} 的白名单，与 §3.6.5 的字段表一致（**含 auto，与 §3.6.6 不同**） */
    private static final Set<String> RETRIEVAL_MODES = Set.of("auto", "vector", "hybrid");

    /** {@code auto} = 让服务端挑。Java 不下发这个值 —— <b>由 kb-ai 按自己的能力挑</b> */
    private static final String MODE_AUTO = "auto";

    /** 最多带多少条历史消息（约 10 轮）。§4.3 明确要求"长度由调用方截断" */
    private static final int HISTORY_MAX_MESSAGES = 20;

    /** 单条历史正文的上限。历史是用来维持上下文连贯的，不是用来精确复述的 */
    private static final int HISTORY_PER_MESSAGE_MAX = 2000;

    /** 全部历史正文的总字符预算。超了就丢最旧的（最新的那一轮永远保留） */
    private static final int HISTORY_MAX_CHARS = 8000;

    private static final String TRUNCATED_MARK = "…（已截断）";

    private final AiClient aiClient;
    private final VisibleScopeResolver scopeResolver;
    private final ChatSessionService chatSessionService;
    private final ChatMessageMapper chatMessageMapper;
    private final ChatSessionMapper chatSessionMapper;
    private final ChatJsonCodec jsonCodec;
    private final ChatSseWriter sseWriter;
    private final RetrievalLogService retrievalLogService;
    private final UserAiConfigService userAiConfigService;

    /** Jackson 3（{@code tools.jackson.databind}，Boot 4 的默认 JSON 库） */
    private final ObjectMapper objectMapper;

    @Override
    public void chat(ChatReq req, HttpServletResponse response) {
        LoginUser current = UserContext.require();
        long startedAt = System.currentTimeMillis();
        String traceId = resolveTraceId();
        String question = req.getQuestion().trim();

        // ---- 0. 纯参数校验：在任何写库之前做掉，免得为一个非法参数留下一个空会话 ----
        String mode = normalizeMode(req.getRetrievalMode());

        // ---- 0.5 每用户的模型凭据（待定项 ⑬ 方案 A）----
        // 位置是刻意的，两个理由：
        // ① 它只读"我自己那一行"，与会话/权限无关，所以可以最早做；
        // ② 它的唯一失败形态是"密文解不开"（主密钥换过）—— 那是**每条消息都会失败**的
        //    状态故障，必须在开流前变成一个可读的 JSON。放进 relayFromPython 的话，
        //    用户看到的是流里冒出一个 error 帧，而这一轮还白建了一个会话、写了一行占位消息。
        // 代价：可见范围为空、本轮注定拒答时也会先查一次这张表。一条主键查询，接受。
        AiCredential credential = userAiConfigService.credential();

        // ---- 1. 会话：不传就新建；传了就验归属（10004 / 10003）----
        ChatSession session = resolveSession(req);

        // ---- 2. 可见范围：与检索调试同一份算法（§4.2 的硬性要求在这里落地）----
        RetrievalScope scope = scopeResolver.resolve(current, userRequestedKbIds(req, session));

        // ---- 3. 历史轮次：必须在写入本轮提问**之前**读，否则本轮问题会同时出现在
        //         question 与 history 里（模型会看到同一个问题被问了两遍）----
        List<AiChatMessage> history = loadHistory(session.getId());

        // ---- 4. 落 user 消息 + 插入 assistant 占位行拿到雪花 ID（见类注释第 2/3 条）----
        insertUserMessage(session.getId(), question);
        long messageId = insertAssistantPlaceholder(session.getId());

        // ---- 5. 开流。★ 这一步之后，失败就只能用流内事件表达了（见 ChatStreamService 接口注释）----
        OutputStream out = openStream(response, traceId);
        ChatSseTee.Collected collected;
        if (out == null) {
            // 连输出流都拿不到（客户端在第一个字节之前就断了）。没地方可写，但这一轮仍要收尾 ——
            // 否则占位行永远是空的，检索日志也会少一条
            collected = ChatSseTee.Collected.streamNotOpened(
                    ResultCode.AI_UNAVAILABLE.getCode(), ResultCode.AI_UNAVAILABLE.getMessage());
        } else if (scope.isEmpty()) {
            collected = writePreFlightRejection(out, session, messageId, traceId, startedAt, scope, current);
        } else {
            collected = relayFromPython(out, req, session, scope, history, messageId, traceId, question, mode,
                    credential);
        }

        // ---- 6. 收尾：无论上面走哪条路、成功还是失败，都要落库（见类注释第 4 条）----
        finishTurn(session.getId(), messageId, collected, question, traceId, scope,
                System.currentTimeMillis() - startedAt);
    }

    /**
     * 设 SSE 响应头并取输出流 —— <b>这就是"开流"那个动作本身</b>。
     *
     * <p>之所以由本层做而不是 Controller：那几个头一旦设上（尤其是
     * {@code Content-Type: text/event-stream}），后面任何异常都没法再渲染成 JSON 了。
     * 而"什么时候真的开始写"只有本层知道。真机踩过一次，见 {@code ChatStreamService} 的接口注释。
     *
     * @return 输出流；客户端已经断开时返回 {@code null}（调用方按"这一轮没送出去"处理）
     */
    private OutputStream openStream(HttpServletResponse response, String traceId) {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(ChatSseWriter.CONTENT_TYPE);
        response.setHeader("Cache-Control", "no-cache, no-transform");
        // 给 nginx 看的：别把整条流攒完再发（部署侧 location = /api/ai/chat 也有 proxy_buffering off）
        response.setHeader("X-Accel-Buffering", "no");
        try {
            return response.getOutputStream();
        } catch (IOException e) {
            log.warn("拿不到响应输出流 traceId={}（客户端在第一个字节之前就断了？）：{}", traceId, e.toString());
            return null;
        }
    }

    // ==================================================================
    // 参数与会话
    // ==================================================================

    /**
     * {@code retrievalMode} 归一化。空 → {@code auto}（§3.6.5 的默认值）；认不出的值 → {@code 10001}。
     *
     * <p><b>{@code auto} 不会被下发给 Python</b>（见 {@link #relayFromPython}）：谁有能力谁挑 ——
     * Java 并不知道 kb-ai 有没有配向量检索，而"要不要用 hybrid"恰恰取决于那个。
     * 所以 {@code auto} 的落地形式就是"这个字段不发"，由 kb-ai 用它的默认模式。
     */
    private String normalizeMode(String raw) {
        if (!StringUtils.hasText(raw)) {
            return MODE_AUTO;
        }
        String value = raw.trim().toLowerCase();
        if (!RETRIEVAL_MODES.contains(value)) {
            throw new BizException(ResultCode.PARAM_INVALID, "retrievalMode 只能是 auto、vector 或 hybrid");
        }
        return value;
    }

    /** 不传 {@code sessionId} 就新建（§3.6.5），传了则必须是我的会话 */
    private ChatSession resolveSession(ChatReq req) {
        if (!StringUtils.hasText(req.getSessionId())) {
            // 标题取首问前 20 字 —— 会话列表别一排「新会话」（2026-10-24 定）
            return chatSessionService.createForChat(req.getKbIds(), req.getQuestion());
        }
        return chatSessionService.requireOwned(IdUtils.parseLong(req.getSessionId(), "会话 ID"));
    }

    /**
     * 这一轮要限定的知识库：<b>请求里给的优先，没有就用会话里存的</b>，都没有则 null（= 全部可见）。
     *
     * <p>为什么请求优先而不是会话优先：§3.6.1 里会话存的是"用户建会话时的意图"，
     * 而用户可以在提问时临时收窄范围（§3.6.5 的 {@code kbIds} 字段就是干这个的）。
     * 反过来"会话限定得比请求更死"会让用户改不了主意。
     */
    private List<String> userRequestedKbIds(ChatReq req, ChatSession session) {
        if (req.getKbIds() != null && !req.getKbIds().isEmpty()) {
            return req.getKbIds();
        }
        return jsonCodec.readStringArray(session.getKbIds(), session.getId());
    }

    // ==================================================================
    // 历史消息
    // ==================================================================

    /**
     * 组装多轮上下文（§4.3：历史由 Java 从库里的消息记录组装）。
     *
     * <p>三道上限都是刻意的（§4.3 的 {@code history} 注释要求"由调用方截断"）：
     * 条数 20、单条 2000 字、总计 8000 字。<b>截断顺序是从最新往回取</b>，
     * 于是"刚刚那一轮"永远在上下文里，丢掉的是更早的对话 —— 反过来做的话，
     * 用户紧接着追问"那它呢？"会得不到任何上下文。
     *
     * <p>正文为空的 assistant 消息<b>跳过</b>：那是上一轮流没跑完留下的占位行
     * （见类注释第 3 条），把它当历史喂给模型等于让模型看到一句空回答。
     */
    private List<AiChatMessage> loadHistory(Long sessionId) {
        List<ChatMessageRow> rows = chatMessageMapper.selectBySession(sessionId);
        List<AiChatMessage> picked = new ArrayList<>();
        int total = 0;
        for (int i = rows.size() - 1; i >= 0 && picked.size() < HISTORY_MAX_MESSAGES; i--) {
            ChatMessageRow row = rows.get(i);
            String content = truncate(row.getContent());
            if (content.isEmpty()) {
                continue;
            }
            if (total + content.length() > HISTORY_MAX_CHARS) {
                break;
            }
            total += content.length();
            picked.add(message(row.getRole(), content));
        }
        // 倒着取的，交给 Python 之前翻回正序（模型看到的对话顺序必须是时间顺序）
        Collections.reverse(picked);
        return picked;
    }

    private static String truncate(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.strip();
        return trimmed.length() <= HISTORY_PER_MESSAGE_MAX
                ? trimmed
                : trimmed.substring(0, HISTORY_PER_MESSAGE_MAX) + TRUNCATED_MARK;
    }

    private static AiChatMessage message(String role, String content) {
        AiChatMessage item = new AiChatMessage();
        item.setRole(role);
        item.setContent(content);
        return item;
    }

    // ==================================================================
    // 落库
    // ==================================================================

    private void insertUserMessage(Long sessionId, String question) {
        ChatMessage message = new ChatMessage();
        message.setSessionId(sessionId);
        message.setRole(ChatMessage.ROLE_USER);
        message.setContent(question);
        // rejected 列是 NOT NULL DEFAULT 0，这里显式给 0：靠"字段为 null 就被省略、再由
        // DDL 默认值兜"是能跑，但读代码的人没法从这一行看出它最终是 0
        message.setRejected(0);
        chatMessageMapper.insert(message);
    }

    /**
     * 插一行空正文的 assistant 占位消息，<b>只为拿到 MyBatis-Plus 分配的雪花 ID</b>
     * （见类注释第 2/3 条）。正文由 {@link #finishTurn} 回填。
     */
    private long insertAssistantPlaceholder(Long sessionId) {
        ChatMessage placeholder = new ChatMessage();
        placeholder.setSessionId(sessionId);
        placeholder.setRole(ChatMessage.ROLE_ASSISTANT);
        placeholder.setContent("");
        placeholder.setRejected(0);
        chatMessageMapper.insert(placeholder);
        return placeholder.getId();
    }

    /**
     * 一轮的收尾：回填 assistant 消息、推 {@code last_message_at}、写检索日志。
     *
     * <p>这个方法<b>必须容忍"这一轮失败了"</b> —— 上面的流可能只吐了半句，
     * 也可能一个字节都没吐（出站 503）。处置是：
     * <ul>
     *   <li>正文取"已经吐给前端的那部分"；</li>
     *   <li>如果一个字都没有、而这一轮是失败的，就把 {@code error} 事件里那句文案落库 ——
     *       历史里显示"知识库服务暂不可用"比显示一个空气泡有用得多，
     *       而且它不是编造内容，它就是用户当时看到的那句话；</li>
     *   <li>{@code rejected} 只在<b>真拒答</b>时为 1。失败不是拒答，
     *       把它记成拒答会污染统计看板的拒答率（§3.3.6）。</li>
     * </ul>
     */
    private void finishTurn(Long sessionId, long messageId, ChatSseTee.Collected collected,
                            String question, String traceId, RetrievalScope scope, long latencyMs) {
        int latency = clampToInt(latencyMs);
        String answer = collected.answer();
        if (answer.isEmpty() && collected.failed()) {
            answer = StringUtils.hasText(collected.errorMessage())
                    ? collected.errorMessage() : ResultCode.AI_UNAVAILABLE.getMessage();
        }

        // 只带要改的字段：updateById 写的是"实体里的非 null 字段"，
        // 拿一个只有 id 的实体去更新，就不会碰 created_at / role 这些不该动的列
        ChatMessage patch = new ChatMessage();
        patch.setId(messageId);
        patch.setContent(answer);
        patch.setCitations(collected.citationsJson());
        patch.setLatencyMs(latency);
        patch.setRejected(collected.rejected() ? 1 : 0);
        chatMessageMapper.updateById(patch);

        int touched = chatSessionMapper.touchLastMessageAt(sessionId);
        if (touched == 0) {
            // 会话在流式回答期间被删了（另一个标签页删的）。不是错误，但要说一声：
            // 这条消息现在挂在一条已删的会话下，正常查询不会再取到它
            log.warn("收尾时会话已不存在或已删 sessionId={} messageId={}（流式期间被删？）",
                    sessionId, messageId);
        }

        writeRetrievalLog(traceId, sessionId, messageId, question, scope, collected, latency);

        log.info("问答结束 traceId={} sessionId={} messageId={} 拒答={} 失败={} 命中={} 片段={} 正文={} 字 引用={} "
                        + "耗时={}ms（Python 自报 {}ms）",
                traceId, sessionId, messageId, collected.rejected(), collected.failed(),
                collected.hit(), collected.segmentIds().size(),
                collected.answer().length(), collected.citationsJson() == null ? 0 : 1,
                latency, collected.upstreamLatencyMs());
    }

    /**
     * 写一行检索日志（§3.7.2 的同一张表、同一个 Service，只是不经 HTTP 回调）。
     *
     * <p><b>{@code kbId} 只在"只限定了 1 个库"时才填，多库一律 NULL</b>：
     * 那一列是单值，而本次检索可能横跨多个库。填第一个 = 把统计栽到一个可能没参与的库上，
     * 而 §3.3.6 的按库统计会因此偏移 —— 与 V4 迁移注释里那条"宁可漏统计也不猜库名"同一条口径。
     */
    private void writeRetrievalLog(String traceId, Long sessionId, long messageId, String question,
                                   RetrievalScope scope, ChatSseTee.Collected collected, int latency) {
        RetrievalLogReq logReq = new RetrievalLogReq();
        logReq.setTraceId(traceId);
        logReq.setSessionId(String.valueOf(sessionId));
        logReq.setMessageId(String.valueOf(messageId));
        logReq.setKbId(scope.kbIds().size() == 1 ? scope.kbIds().get(0) : null);
        logReq.setQuestion(question);
        logReq.setHit(collected.hit());
        logReq.setRejected(collected.rejected());
        logReq.setTopScore(collected.topScore() == null ? null : BigDecimal.valueOf(collected.topScore()));
        logReq.setSegmentIds(collected.segmentIds());
        logReq.setLatencyMs(latency);
        retrievalLogService.save(logReq);
    }

    // ==================================================================
    // 两条流
    // ==================================================================

    /**
     * 可见范围为空 → <b>不调 Python</b>，Java 自己产出拒答流。
     *
     * <p>为什么不"带着空集合去问 Python"：§4.2 的硬性要求是空集合不能下发 ——
     * 对面把它理解成"不过滤"就是一次全库检索，也就是跨部门泄漏。
     * 这条在 {@code ChatProxyServiceImpl}（检索调试）那边已经是既有行为，问答不能例外
     * （例外会造出"检索调试拦住了、问答没拦"这种没人能解释的差别）。
     */
    private ChatSseTee.Collected writePreFlightRejection(OutputStream out, ChatSession session,
                                                         long messageId, String traceId,
                                                         long startedAt, RetrievalScope scope,
                                                         LoginUser current) {
        log.warn("问答短路：可见范围为空，不调 Python，直接拒答。userId={} deptId={} deptIds={} kbIds={}",
                current.id(), current.deptId(), scope.deptIds(), scope.kbIds());
        try {
            sseWriter.writePreFlightRejection(out, String.valueOf(session.getId()),
                    String.valueOf(messageId), traceId, System.currentTimeMillis() - startedAt);
        } catch (IOException | RuntimeException e) {
            // 前端多半在拿到第一帧之前就断了。不外抛：抛出去只会让这一轮在库里留下一行空正文
            log.warn("写短路拒答流失败（前端可能已断开）：{}", e.toString());
        }
        return ChatSseTee.Collected.preFlightRejection(SseEvents.NO_CONTEXT_TEXT);
    }

    /**
     * 正常链路：把 Python 的 SSE 流透传给前端，同时解析一份副本用于落库。
     *
     * <p>失败只可能是 {@code RuntimeException}：{@code AiClient#chat} 已经把出站故障
     * 收敛成 {@code BizException}（{@code 40001} / {@code 40002}），
     * 连"写到一半连接断了"也会被 Spring 的 RestClient 包成 {@code ResourceAccessException}
     * 再翻译过来 —— 两种都在这里的 catch 里，处理方式也一样。
     */
    private ChatSseTee.Collected relayFromPython(OutputStream out, ChatReq req, ChatSession session,
                                                 RetrievalScope scope, List<AiChatMessage> history,
                                                 long messageId, String traceId, String question,
                                                 String mode, AiCredential credential) {
        AiChatReq aiRequest = new AiChatReq();
        aiRequest.setQuestion(question);
        aiRequest.setSessionId(String.valueOf(session.getId()));
        // 待定项 ⑭：Java 生成、传下去，两端 messageId 就是同一个值
        aiRequest.setMessageId(String.valueOf(messageId));
        aiRequest.setDeptIds(scope.deptIds());
        aiRequest.setKbIds(scope.kbIds());
        aiRequest.setTopK(req.getTopK() == null ? TOP_K_DEFAULT : req.getTopK());
        if (!MODE_AUTO.equals(mode)) {
            // auto 不下发（待定项 ⑮ 的定案，方案 B）：**挑模式的责任放在 kb-ai** ——
            // 只有它知道自己的部署里有没有向量检索。Java 这边只能猜，而猜错的代价是
            // "没接 embedding 的机器上，经 Java 的问答在检索那一步就 503"。
            // 显式要了 vector/hybrid 的照旧下发，改由 kb-ai 在缺能力时 503（不降级）。
            aiRequest.setRetrievalMode(mode);
        }
        // §3.6.5 的默认是 true。kb-ai 目前没有精排实现，传 true 只会让它记一条 WARN —— 但
        // "文档说默认 true 而契约没这一项"是文档的问题，不该靠悄悄改默认值来绕开
        aiRequest.setEnableRerank(req.getEnableRerank() == null || req.getEnableRerank());
        aiRequest.setHistory(history);
        aiRequest.setTemperature(req.getTemperature());

        ChatSseTee tee = new ChatSseTee(out, objectMapper);
        try {
            aiClient.chat(aiRequest, credential, tee);
        } catch (RuntimeException e) {
            int code = e instanceof BizException biz
                    ? biz.getResultCode().getCode() : ResultCode.SYSTEM_ERROR.getCode();
            String message = e instanceof BizException biz
                    ? biz.getMessage() : ResultCode.SYSTEM_ERROR.getMessage();
            log.warn("问答出站失败 traceId={} code={} message={} 已发帧={} 已收正文={} 字",
                    traceId, code, message, tee.frames(), tee.answer().length());
            // §3.6.5 把失败定义成流内的 error 事件；而且此刻响应头已经是 text/event-stream，
            // 再让全局异常处理器写 JSON 会得到"SSE 内容类型 + JSON 身子"，浏览器侧直接报错
            writeErrorQuietly(out, code, message);
            // 保留 tee 已经观察到的东西（正文、片段），再把错误补上
            return tee.collected().withError(code, message);
        }
        ChatSseTee.Collected collected = tee.collected();
        if (collected.frames() == 0) {
            // 对端答了 200，却没有一个完整帧 —— 这种失败**不会抛任何异常**：流正常结束、
            // 落库也正常完成，只是正文是空的。不记一笔的话，现象是"这次的回答是空的，
            // 而库里看起来像正常答完了"，排查时无从下手（同 LESSONS 里"静默失效"那一族）。
            log.warn("问答的流里没有任何完整帧 traceId={}（对端 200 但没有事件？）", traceId);
        }
        return collected;
    }

    private void writeErrorQuietly(OutputStream out, int code, String message) {
        try {
            sseWriter.writeError(out, code, message);
        } catch (IOException | RuntimeException e) {
            log.warn("写 SSE error 帧失败（前端可能已断开）：{}", e.toString());
        }
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /**
     * 取本次的 traceId。理论上一定取得到（{@code TraceIdFilter} 是优先级最高的过滤器），
     * 取不到时补一个随机值并 WARN —— §3.6.5 的 {@code start} 事件里它是必填，
     * 而一个对不上链路的 traceId 只是没用来排查，不该让整轮问答失败。
     */
    private static String resolveTraceId() {
        String traceId = TraceId.current();
        if (StringUtils.hasText(traceId)) {
            return traceId;
        }
        String generated = TraceId.generate();
        log.warn("问答不在请求线程上（取不到 MDC 的 traceId），本次补一个随机值 {}，它无法与任何请求链路对应",
                generated);
        return generated;
    }

    /** 列宽是 {@code INT}，而一次问答的毫秒数不会接近上限；钳一下只是防溢出成一个负数 */
    private static int clampToInt(long value) {
        return (int) Math.min(Math.max(value, 0L), Integer.MAX_VALUE);
    }
}
