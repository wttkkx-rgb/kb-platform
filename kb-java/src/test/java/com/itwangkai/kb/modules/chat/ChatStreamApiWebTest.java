package com.itwangkai.kb.modules.chat;

import com.itwangkai.kb.ai.AiCredential;
import com.itwangkai.kb.security.TestHttp;
import com.itwangkai.kb.support.StubHttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;

import java.io.IOException;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /api/ai/chat}（§3.6.5 的 SSE 问答）的真容器 + 真 HTTP 测试。
 *
 * <p><b>为什么不是 MockMvc</b>：这里要断言的是「安全层的过滤器链 + Bean Validation +
 * 会话归属 + 权限集合下发 + <b>SSE 字节的原样透传</b> + 两条消息的落库 + 检索日志」
 * 叠在一起的结果。MockMvc 绕过过滤器链与真实响应输出，"未登录 401"、
 * "响应体与对端逐字节一致"这两类断言都会变成空的。
 *
 * <p><b>用真桩而不是 mock 掉 AiClient</b>：这一层要验的东西恰好都在 HTTP 客户端里 ——
 * 流式响应体有没有被缓冲、Java 实际发出去的 {@code deptIds}/{@code kbIds} 是什么、
 * 收到 503 之后前端看到的到底是 200 还是错误码。mock 掉客户端等于把要测的那一层换成替身
 * （{@code LESSONS} 第 27 条：替身覆写一半 = 假绿）。
 *
 * <p><b>夹具</b>见 {@code sql/reset-chat-api.sql}（每个方法前重置两张会话表）。
 * 本类还会写 {@code ai_retrieval_log}（§3.6.5 要求 Java 侧写检索日志），
 * 所以 {@code @AfterEach} 必须把那些行清掉 —— 那张表是 {@code KbStatsApiWebTest}
 * 在数的，留一行就会让它红。清理靠固定的 {@code X-Trace-Id}，见 {@link #TRACE_ID}。
 *
 * <p><b>这里证不了的一件事</b>：{@code chat_session.updated_at} 的
 * {@code ON UPDATE CURRENT_TIMESTAMP(3)} —— H2 对它的支持与 MySQL 不一致
 * （{@code schema-kbdemo.sql} 里那一列故意没带 ON UPDATE），由真机脚本验。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Sql(scripts = "classpath:sql/reset-chat-api.sql",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@DisplayName("/api/ai/chat：SSE 透传、权限下发、两条消息与检索日志的落库")
class ChatStreamApiWebTest {

    private static final String PASSWORD = "admin123456";

    /** 种子用户：zhangsan=2（研发部 1001）、lisi=3（人力资源部 1002） */
    private static final long USER_ZHANGSAN = 2L;

    /** 夹具会话（见 reset-chat-api.sql）：9841 是我的、有历史消息；9844 是 lisi 的 */
    private static final long SESSION_MINE = 9841L;
    private static final long SESSION_OTHERS = 9844L;
    private static final long SESSION_ABSENT = 9899L;

    /**
     * zhangsan <b>看不见</b>的知识库（9003 是 lisi 的私有库）。
     * 用它把"可见范围为空"这条 fail-closed 路径在真容器上构造出来。
     */
    private static final String KB_INVISIBLE = "9003";

    private static final String TRACE_ID = "chatstream-trace";

    /** 桩的开关：问题里带这个标记时回拒答流 */
    private static final String REJECT_MARKER = "让我拒答";

    /** 桩的开关：问题里带这个标记时回 503（模拟"Python 起来了但内部报错"） */
    private static final String UNAVAILABLE_MARKER = "让桩不可用";

    /**
     * 本轮的提问，<b>刻意与夹具历史里那句（"年假怎么计算？"）不同</b>：
     * 两句一样的话就分不清请求体里出现的那次到底是"历史"还是"本轮问题"，
     * 于是"本轮问题被混进历史"这个 bug 测不出来。
     */
    private static final String QUESTION = "年假有多少天？";

    /**
     * 代传用例用的假 Key。长度 26（≥12）所以会走"留前 3 后 4"的打码分支，
     * 且**整串断言** —— 断言里出现明文是有意的：它本来就是编的，而"传的是不是同一串"
     * 只有整串比对才靠得住（拿打码值去断等于什么都没断）。
     */
    private static final String FORWARDED_KEY = "sk-chat-forward-aaaa-bbbb-9999";

    private static final Pattern MESSAGE_ID = Pattern.compile("\"messageId\":\"(\\d+)\"");
    private static final Pattern SESSION_ID = Pattern.compile("\"sessionId\":\"(\\d+)\"");

    private static final StubHttpServer STUB = startStub();

    private static StubHttpServer startStub() {
        try {
            return StubHttpServer.start(ChatStreamApiWebTest::respond);
        } catch (IOException e) {
            throw new IllegalStateException("kb-ai 桩起不来", e);
        }
    }

    /**
     * 桩的应答。两种 SSE 形态都按真实 kb-ai 的字节写（帧以空行结束、{@code data} 单行、中文不转义）——
     * 因为下面有一条断言是"响应体与它逐字节一致"，这份夹具就是跨语言契约的样本。
     */
    private static StubHttpServer.Answer respond(StubHttpServer.Request request) {
        String body = request.body() == null ? "" : request.body();
        if (body.contains(REJECT_MARKER)) {
            return StubHttpServer.Answer.sse(rejectionStream(echo(body, "sessionId"), echo(body, "messageId")));
        }
        if (body.contains(UNAVAILABLE_MARKER)) {
            // 模拟 kb-ai 还没接大模型时的那条 503（Python 答了，只是答的不是成功）
            return StubHttpServer.Answer.status(503);
        }
        return StubHttpServer.Answer.sse(generationStream(echo(body, "sessionId"), echo(body, "messageId")));
    }

    /**
     * 把请求里的一个字符串字段原样回显到 {@code start} 里 —— 真实的 kb-ai 就是这么做的
     * （Java 传了就用它，见待定项 ⑭）。测试据此断言"前端看到的 messageId 与落库那一行是同一个"。
     *
     * <p><b>{@code sessionId} 也必须回显，不能写死</b>：不传会话时 Java 会新建一个，
     * 写死的话"下发给 Python 的 sessionId 就是新建的那个"这条断言会永远绿（它比的是夹具里的常量）。
     */
    private static String echo(String requestBody, String field) {
        Matcher matcher = Pattern.compile("\"" + field + "\":\"(\\d+)\"").matcher(requestBody);
        return matcher.find() ? matcher.group(1) : "0";
    }

    private static String generationStream(String sessionId, String messageId) {
        return "event: start\ndata: {\"sessionId\":\"" + sessionId + "\",\"messageId\":\"" + messageId
                + "\",\"traceId\":\"" + TRACE_ID + "\"}\n\n"
                + "event: stage\ndata: {\"stage\":\"retrieving\",\"text\":\"正在检索知识库…\"}\n\n"
                + "event: retrieval\ndata: {\"segments\":[{\"segmentId\":\"9701\",\"docId\":\"9002\","
                + "\"docTitle\":\"研发规范 v1\",\"headingPath\":\"研发规范 > 一、分支策略\","
                + "\"pageNo\":3,\"score\":0.83}]}\n\n"
                + "event: stage\ndata: {\"stage\":\"generating\",\"text\":\"正在生成回答…\"}\n\n"
                + "event: delta\ndata: {\"text\":\"按员工手册\"}\n\n"
                + "event: delta\ndata: {\"text\":\"，年假按工龄计算。\"}\n\n"
                + "event: citation\ndata: {\"citations\":[{\"index\":1,\"docId\":\"9002\","
                + "\"docTitle\":\"研发规范 v1\",\"headingPath\":\"研发规范 > 一、分支策略\","
                + "\"pageNo\":3,\"segmentId\":\"9701\",\"snippet\":\"满一年五天\"}]}\n\n"
                + "event: done\ndata: {\"messageId\":\"" + messageId
                + "\",\"latencyMs\":2410,\"rejected\":false,\"finishReason\":\"stop\"}\n\n";
    }

    private static String rejectionStream(String sessionId, String messageId) {
        return "event: start\ndata: {\"sessionId\":\"" + sessionId + "\",\"messageId\":\"" + messageId
                + "\",\"traceId\":\"" + TRACE_ID + "\"}\n\n"
                + "event: stage\ndata: {\"stage\":\"retrieving\",\"text\":\"正在检索知识库…\"}\n\n"
                + "event: retrieval\ndata: {\"segments\":[]}\n\n"
                + "event: stage\ndata: {\"stage\":\"grading\",\"text\":\"正在判断依据是否充分…\"}\n\n"
                + "event: delta\ndata: {\"text\":\"未找到相关依据\"}\n\n"
                + "event: done\ndata: {\"messageId\":\"" + messageId
                + "\",\"latencyMs\":3,\"rejected\":true,\"reason\":\"no_context\",\"code\":40003}\n\n";
    }

    @DynamicPropertySource
    static void aiBaseUrl(DynamicPropertyRegistry registry) {
        registry.add("kb.ai.base-url", STUB::baseUrl);
        // 模型地址仅作为代传夹具，不会访问；与本地 Ollama 一起在测试上下文精确批准。
        registry.add("kb.ai.allowed-model-base-urls[0]", () -> "https://user-a.example.com/v1");
        registry.add("kb.ai.allowed-model-base-urls[1]", () -> "http://127.0.0.1:11434/v1");
    }

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcTemplate jdbc;

    private TestHttp http;
    private String zhangsan;
    private String admin;

    /**
     * 本用例开始前桩已经收到过多少次请求。
     *
     * <p><b>必须记基线，不能断言 {@code requestCount() == 0}</b>：桩是<b>类级静态</b>的
     * （{@code @DynamicPropertySource} 要在容器启动前拿到它的地址），所以它的计数跨用例累积 ——
     * 直接断 0 会拿到上一个用例留下的数字，报出来是"expected 0 but was 9"这种看着像被测代码坏了的错。
     * 这与 {@code tools/verify/} 脚本里"每步先 mark = len(requests)"是同一条教训。
     */
    private int stubCallsBefore;

    @BeforeEach
    void setUp() throws Exception {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        stubCallsBefore = STUB.requestCount();
        zhangsan = login("zhangsan");
        admin = login("admin");
        clearPlatformConfig();
        login("lisi"); // 只是为了确认种子用户可用（越权用例要拿 lisi 的会话）
    }

    /**
     * 自己造的检索日志自己收。
     *
     * <p>不整表清 {@code ai_retrieval_log}：那张表 {@code KbStatsApiWebTest} 也在用，
     * 而本类每次请求都带了固定的 {@code X-Trace-Id}，按它删既准确又不碰别人的数据。
     */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM ai_retrieval_log WHERE trace_id = ?", TRACE_ID);
        clearPlatformConfig();
        jdbc.update("DELETE FROM user_ai_config WHERE id = 9873");
    }

    // ==================================================================
    // 一、开流之前就该拒绝的（此时一个字节都还没写）
    // ==================================================================

    @Test
    @DisplayName("未登录 → 401 / 10002，且不调 Python（安全层在 MVC 之前）")
    void anonymousIsUnauthorized() throws Exception {
        TestHttp.Resp r = chat(questionBody(QUESTION), null);

        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
        assertPythonNotCalled();
    }

    @Test
    @DisplayName("question 为空 → 400 / 10001（参数校验在开流之前，所以照常是 JSON 错误）")
    void blankQuestionIsRejected() throws Exception {
        TestHttp.Resp r = chat("{\"question\":\"   \"}", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertPythonNotCalled();
    }

    @Test
    @DisplayName("★ 认不出的 retrievalMode → 10001，且**不留下一个空会话**")
    void unknownModeIsRejectedBeforeAnyWrite() throws Exception {
        long sessionsBefore = sessionCount();

        TestHttp.Resp r = chat("{\"question\":\"" + QUESTION + "\",\"retrievalMode\":\"bm25-only\"}", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertPythonNotCalled();
        assertThat(sessionCount()).as("参数非法时不该建会话").isEqualTo(sessionsBefore);
    }

    @Test
    @DisplayName("会话不是我的 → 403 / 10003，且一条消息都没写")
    void othersSessionIsForbidden() throws Exception {
        TestHttp.Resp r = chat(sessionBody(SESSION_OTHERS, QUESTION), zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertPythonNotCalled();
        assertThat(aliveMessagesOf(SESSION_OTHERS)).as("越权的会话不该多出消息").isZero();
    }

    @Test
    @DisplayName("会话不存在 → 404 / 10004")
    void missingSessionIsNotFound() throws Exception {
        TestHttp.Resp r = chat(sessionBody(SESSION_ABSENT, QUESTION), zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
        assertPythonNotCalled();
    }

    @Test
    @DisplayName("★ 带 Accept: text/event-stream 时，开流前的失败仍要是可读的 JSON（真机踩过：会变成空壳）")
    void failuresAreReadableEvenWithEventStreamAccept() throws Exception {
        // 这个头是 §3.6.5 的原文会让客户端带上的。而失败时服务端只能回 JSON ——
        // 如果让它走 Spring 的内容协商，就会因为"没有能把 Result 写成事件流的转换器"而
        // 抛 HttpMediaTypeNotAcceptableException，最终变成 500 + 容器默认错误页（没有 code）。
        Map<String, String> sseAccept = Map.of("X-Trace-Id", TRACE_ID, "Accept", "text/event-stream");

        TestHttp.Resp notFound = http.postJson("/api/ai/chat",
                sessionBody(SESSION_ABSENT, QUESTION), zhangsan, sseAccept);
        assertThat(notFound.status()).as(notFound.body()).isEqualTo(404);
        assertThat(notFound.body()).contains("\"code\":10004");

        TestHttp.Resp forbidden = http.postJson("/api/ai/chat",
                sessionBody(SESSION_OTHERS, QUESTION), zhangsan, sseAccept);
        assertThat(forbidden.status()).as(forbidden.body()).isEqualTo(403);
        assertThat(forbidden.body()).contains("\"code\":10003");

        TestHttp.Resp invalid = http.postJson("/api/ai/chat", "{\"question\":\"   \"}",
                zhangsan, sseAccept);
        assertThat(invalid.status()).as(invalid.body()).isEqualTo(400);
        assertThat(invalid.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("成功路径带 Accept: text/event-stream 照常出流（这个头是可选的，不是前提）")
    void successStillStreamsWithEventStreamAccept() throws Exception {
        TestHttp.Resp r = http.postJson("/api/ai/chat", sessionBody(SESSION_MINE, QUESTION), zhangsan,
                Map.of("X-Trace-Id", TRACE_ID, "Accept", "text/event-stream"));

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.header("Content-Type")).contains("text/event-stream");
        assertThat(r.body()).contains("event: done");
    }

    // ==================================================================
    // 二、正常生成：逐字节透传 + 两条消息 + 检索日志
    // ==================================================================

    @Test
    @DisplayName("★ 响应体与对端逐字节一致（是透传，不是解析后重新序列化）")
    void streamIsRelayedByteForByte() throws Exception {
        // messageId 用一个纯数字占位，这样两边 normalize 之后可比 —— 真实值由 Java 生成、
        // 每次都不一样（雪花号），拿它当对比目标没有意义
        String expected = generationStream(String.valueOf(SESSION_MINE), "1");

        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.header("Content-Type")).contains("text/event-stream");
        assertThat(normalizeMessageId(r.body())).isEqualTo(normalizeMessageId(expected));
    }

    @Test
    @DisplayName("SSE 该有的三个响应头都在（Content-Type / no-transform / X-Accel-Buffering）")
    void sseHeadersAreSet() throws Exception {
        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        assertThat(r.header("Content-Type")).contains("text/event-stream");
        assertThat(r.header("Cache-Control")).contains("no-transform");
        assertThat(r.header("X-Accel-Buffering")).as("缺了它 nginx 会把整条流攒完再发").isEqualTo("no");
    }

    @Test
    @DisplayName("★ 一轮问答落两条消息：user 是提问、assistant 是拼起来的正文 + 引用 + 耗时")
    void bothMessagesArePersisted() throws Exception {
        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        assertThat(r.status()).isEqualTo(200);
        assertThat(userContentsOf(SESSION_MINE)).as("提问也要入库（否则历史只有半边）")
                .endsWith(QUESTION);

        Map<String, Object> assistant = latestAssistantOf(SESSION_MINE);
        assertThat(assistant.get("content")).isEqualTo("按员工手册，年假按工龄计算。");
        assertThat((String) assistant.get("citations"))
                .as("引用按契约的七个字段落库（snippet 也在里面）")
                .contains("\"segmentId\":\"9701\"").contains("\"snippet\":\"满一年五天\"");
        assertThat(intOf(assistant, "latency_ms")).isPositive();
        assertThat(intOf(assistant, "rejected")).as("正常回答不是拒答").isZero();
    }

    @Test
    @DisplayName("★ start / done 里的 messageId 就是库里 assistant 那一行的 id（待定项 ⑭ 的落点）")
    void messageIdMatchesThePersistedRow() throws Exception {
        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        String streamMessageId = firstMatch(r.body(), MESSAGE_ID);
        Long rowId = assistantIdOf(SESSION_MINE);

        assertThat(rowId).isNotNull();
        assertThat(streamMessageId).as("流里的 messageId 必须是 Java 生成、并传给 Python 的那个")
                .isEqualTo(String.valueOf(rowId));
        assertThat(STUB.lastRequest().body()).contains("\"messageId\":\"" + rowId + "\"");
    }

    @Test
    @DisplayName("★ 检索日志落了一行：hit / rejected / segmentIds / 会话与消息都对得上")
    void retrievalLogIsWritten() throws Exception {
        chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        Map<String, Object> log = retrievalLogRow();
        assertThat(intOf(log, "hit")).as("召回了 9701").isEqualTo(1);
        assertThat(intOf(log, "rejected")).isZero();
        assertThat(log.get("question")).isEqualTo(QUESTION);
        assertThat((String) log.get("segment_ids")).contains("9701");
        assertThat(((Number) log.get("session_id")).longValue()).isEqualTo(SESSION_MINE);
        assertThat(((Number) log.get("message_id")).longValue())
                .as("与 assistant 那一行是同一个 ID").isEqualTo(assistantIdOf(SESSION_MINE));
    }

    @Test
    @DisplayName("限定 2 个库时 kb_id 落 NULL（单值列装不下跨库检索，宁可漏统计也不猜一个库名）")
    void multiKbRetrievalLogHasNullKbId() throws Exception {
        chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        assertThat(retrievalLogRow().get("kb_id"))
                .as("会话 9841 限定了 9002 + 9004 两个库").isNull();
    }

    @Test
    @DisplayName("一轮结束后 last_message_at 从 NULL 推到非 NULL（会话列表的排序字段）")
    void lastMessageAtIsTouched() throws Exception {
        assertThat(lastMessageAtOf(9842L)).as("夹具 9842 是「刚建、还没提问」").isNull();

        TestHttp.Resp r = chat(sessionBody(9842L, QUESTION), zhangsan);

        assertThat(r.status()).isEqualTo(200);
        assertThat(lastMessageAtOf(9842L)).isNotNull();
    }

    // ==================================================================
    // 三、下发给 Python 的东西（权限过滤的全部依据）
    // ==================================================================

    @Test
    @DisplayName("★ 下发的 deptIds / kbIds 是最终口径；历史轮次按时间正序、且**不含本轮提问**")
    void requestCarriesScopeAndHistory() throws Exception {
        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        assertThat(r.status()).isEqualTo(200);
        String sent = STUB.lastRequest().body();
        assertThat(sent).contains("\"deptIds\":[\"1001\",\"1000\"]");
        assertThat(sent).as("会话限定了 9002 + 9004，与可见集合求交集后原样下发")
                .contains("\"kbIds\":[\"9002\",\"9004\"]");
        assertThat(sent).contains("\"topK\":5");
        assertThat(sent).contains("\"stream\":true");
        assertThat(sent).contains("\"sessionId\":\"9841\"");

        // 历史：9841 里那两条活消息（夹具），必须正序出现
        assertThat(sent).contains("\"content\":\"年假怎么计算？\"");
        assertThat(sent).contains("\"content\":\"按员工手册，年假按工龄计算。\"");
        assertThat(sent.indexOf("年假怎么计算？"))
                .as("历史必须正序：先 user 后 assistant")
                .isLessThan(sent.indexOf("按员工手册，年假按工龄计算。"));

        // ★ 本轮问题只出现在 question 里。如果实现改成"先落库、再读历史"，
        //   它就会同时以 content 的身份出现在 history 里（模型看到同一个问题被问两遍）
        assertThat(sent).contains("\"question\":\"" + QUESTION + "\"");
        assertThat(sent).as("本轮提问不能混进历史").doesNotContain("\"content\":\"" + QUESTION + "\"");
    }

    @Test
    @DisplayName("★ retrievalMode=auto 不落成具体模式（下发的值是 null，由 kb-ai 自己挑）；显式 hybrid 才原样下发")
    void autoModeIsNotResolvedByJava() throws Exception {
        chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);
        // 注意不是"字段不存在"：Jackson 默认会把 null 也序列化出来。对 kb-ai 来说
        // "字段为 null" 与 "不传" 等价（pydantic 的 str|None 都落成 None），
        // 关键是 Java **没有替它选** vector/hybrid —— 那才是 auto 的语义
        assertThat(STUB.lastRequest().body())
                .as("auto 不能被 Java 解析成某个具体模式")
                .contains("\"retrievalMode\":null")
                .doesNotContain("\"retrievalMode\":\"vector\"")
                .doesNotContain("\"retrievalMode\":\"hybrid\"");

        chat("{\"sessionId\":\"9841\",\"question\":\"" + QUESTION + "\",\"retrievalMode\":\"hybrid\"}", zhangsan);
        assertThat(STUB.lastRequest().body()).contains("\"retrievalMode\":\"hybrid\"");
    }

    @Test
    @DisplayName("temperature 与 enableRerank 原样下发（§4.3 漏了 temperature 是文档的问题，不是我们的）")
    void temperatureIsForwarded() throws Exception {
        TestHttp.Resp r = chat("{\"sessionId\":\"9841\",\"question\":\"" + QUESTION
                + "\",\"temperature\":0.2,\"enableRerank\":false}", zhangsan);

        assertThat(r.status()).isEqualTo(200);
        String sent = STUB.lastRequest().body();
        assertThat(sent).contains("\"temperature\":0.2");
        assertThat(sent).contains("\"enableRerank\":false");
    }

    @Test
    @DisplayName("不传 sessionId → 新建会话，且标题 = 首问前 20 字；下发给 Python 的 sessionId 就是新建的那个")
    void sessionIsCreatedWhenAbsent() throws Exception {
        long before = sessionCount();

        TestHttp.Resp r = chat(questionBody(QUESTION), zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(sessionCount()).isEqualTo(before + 1);
        String newSessionId = firstMatch(r.body(), SESSION_ID);
        assertThat(newSessionId).isNotNull();
        assertThat(STUB.lastRequest().body()).contains("\"sessionId\":\"" + newSessionId + "\"");
        Map<String, Object> session = jdbc.queryForMap(
                "SELECT * FROM chat_session WHERE id = ?", Long.valueOf(newSessionId));
        assertThat(((Number) session.get("user_id")).longValue()).isEqualTo(USER_ZHANGSAN);
        // 2026-10-24 起标题不再是「新会话」，而是首问原文的前 20 字
        assertThat(session.get("title")).isEqualTo("年假有多少天？");
    }

    @Test
    @DisplayName("问答自建会话的标题：长问题截到 20 字、换行折叠成空格")
    void autoSessionTitleIsTruncatedPreview() throws Exception {
        String longQuestion = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十尾巴被截掉";
        TestHttp.Resp r = chat(questionBody(longQuestion), zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        String newSessionId = firstMatch(r.body(), SESSION_ID);
        Map<String, Object> session = jdbc.queryForMap(
                "SELECT title FROM chat_session WHERE id = ?", Long.valueOf(newSessionId));
        assertThat(session.get("title")).isEqualTo("一二三四五六七八九十一二三四五六七八九十");
        assertThat(session.get("title").toString()).hasSize(20);
    }

    @Test
    @DisplayName("请求里的 kbIds 优先于会话里存的（用户可以临时收窄范围）")
    void requestKbIdsWinOverSession() throws Exception {
        // 9841 存的是 ["9002","9004"]，这里只要 9001（可见）
        chat("{\"sessionId\":\"9841\",\"question\":\"" + QUESTION + "\",\"kbIds\":[\"9001\"]}", zhangsan);

        assertThat(STUB.lastRequest().body()).contains("\"kbIds\":[\"9001\"]");
    }

    @Test
    @DisplayName("★ 可见范围为空 → Java 短路：**一个请求都不发给 Python**，直接产出拒答流")
    void emptyScopeShortCircuits() throws Exception {
        // zhangsan 看不见 9003（lisi 的私有库）→ 交集为空
        int before = STUB.requestCount();

        TestHttp.Resp r = chat("{\"sessionId\":\"9841\",\"question\":\"" + QUESTION
                + "\",\"kbIds\":[\"" + KB_INVISIBLE + "\"]}", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(STUB.requestCount()).as("★ 空集合绝不能下发 —— 对面可能理解成「不过滤」")
                .isEqualTo(before);
        assertThat(eventsOf(r.body())).containsExactly("start", "retrieval", "delta", "done");
        assertThat(r.body()).contains("\"rejected\":true").contains("\"code\":40003");
        assertThat(r.body()).contains("未找到相关依据");

        Map<String, Object> assistant = latestAssistantOf(SESSION_MINE);
        assertThat(assistant.get("content")).isEqualTo("未找到相关依据");
        assertThat(intOf(assistant, "rejected")).as("拒答要记 1（统计看板的拒答率来源）").isEqualTo(1);

        Map<String, Object> log = retrievalLogRow();
        assertThat(intOf(log, "hit")).isZero();
        assertThat(intOf(log, "rejected")).isEqualTo(1);
        assertThat(log.get("kb_id")).as("可见范围为空时没有可归因的库").isNull();
    }

    // ==================================================================
    // 四、拒答与失败（两条都在开流之后，所以走流内事件）
    // ==================================================================

    @Test
    @DisplayName("Python 报拒答 → assistant.rejected=1、hit=0，且流是原样透传的")
    void rejectionFromPythonIsPersisted() throws Exception {
        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION + REJECT_MARKER), zhangsan);

        assertThat(r.status()).isEqualTo(200);
        assertThat(eventsOf(r.body())).containsExactly("start", "stage", "retrieval", "stage", "delta", "done");
        assertThat(r.body()).contains("\"code\":40003");

        Map<String, Object> assistant = latestAssistantOf(SESSION_MINE);
        assertThat(assistant.get("content")).isEqualTo("未找到相关依据");
        assertThat(intOf(assistant, "rejected")).isEqualTo(1);

        Map<String, Object> log = retrievalLogRow();
        assertThat(intOf(log, "hit")).isZero();
        assertThat(intOf(log, "rejected")).isEqualTo(1);
    }

    @Test
    @DisplayName("★ 出站 503 → 流内 error(40002)，HTTP 仍是 200；**这一轮不算拒答**")
    void upstreamUnavailableBecomesErrorEvent() throws Exception {
        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION + UNAVAILABLE_MARKER), zhangsan);

        assertThat(r.status()).as("已经决定要流了，失败只能用流内事件表达").isEqualTo(200);
        assertThat(r.header("Content-Type")).contains("text/event-stream");
        assertThat(r.body()).contains("event: error");
        assertThat(r.body()).contains("\"code\":40002");
        assertThat(r.body()).as("不把上游业务码直接透给前端当成这一轮的结果").doesNotContain("\"code\":503");

        Map<String, Object> assistant = latestAssistantOf(SESSION_MINE);
        assertThat(assistant.get("content")).as("历史里要能看出这一轮没答出来")
                .isEqualTo("知识库服务暂不可用");
        assertThat(intOf(assistant, "rejected")).as("★ 失败不是拒答，记成拒答会污染拒答率").isZero();

        Map<String, Object> log = retrievalLogRow();
        assertThat(intOf(log, "rejected")).isZero();
        assertThat(intOf(log, "hit")).isZero();
    }

    @Test
    @DisplayName("上一轮流没跑完留下的空正文 assistant 不进历史（否则模型会看到一句空回答）")
    void blankAssistantPlaceholderIsNotHistory() throws Exception {
        // 造一条"占位没回填"的痕迹：9843 里插一条空正文的 assistant 消息
        jdbc.update("INSERT INTO chat_message (id, session_id, role, content, rejected, deleted) "
                + "VALUES (9861, 9843, 'assistant', '', 0, 0)");

        chat(sessionBody(9843L, QUESTION), zhangsan);

        String sent = STUB.lastRequest().body();
        assertThat(sent).contains("\"content\":\"报销流程？\"");
        assertThat(sent).as("空正文的那条必须被跳过").doesNotContain("\"content\":\"\"");
    }

    // ==================================================================
    // 六、管理员平台凭据供普通员工问答（Java 出站时挂 X-Ai-* 头）
    //
    // 这一组的断言对象是**桩收到的请求头**，不是"看起来传过去了"：
    // §3.8 把 Key 加密入库之后，它到底有没有变成下游能用的东西，只有这一层能证明。
    // ==================================================================

    @Test
    @DisplayName("★ 管理员配平台 Key，员工提问 → 三个 X-Ai-* 头原样代传给 kb-ai，明文只出现在头里")
    void platformCredentialIsForwardedToEmployeeChat() throws Exception {
        saveAiConfig(FORWARDED_KEY, "https://user-a.example.com/v1", "user-model-a", admin);

        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        StubHttpServer.Request sent = STUB.lastRequest();
        assertThat(sent.header(AiCredential.HEADER_API_KEY))
                .as("库里存的是密文，出站传的是解密后的明文 —— 这一跳是 ⑬ 的全部内容")
                .isEqualTo(FORWARDED_KEY);
        assertThat(sent.header(AiCredential.HEADER_BASE_URL)).isEqualTo("https://user-a.example.com/v1");
        assertThat(sent.header(AiCredential.HEADER_MODEL)).isEqualTo("user-model-a");
        assertThat(sent.body()).as("Key 只能走头：body 会被排查日志完整打点").doesNotContain(FORWARDED_KEY);
        assertThat(r.body()).as("响应里当然也不该有").doesNotContain(FORWARDED_KEY);
    }

    @Test
    @DisplayName("没配过 AI 配置 → 一个 X-Ai-* 头都不发（交给 kb-ai 用它自己的系统级配置）")
    void absentAiConfigSendsNoHeaders() throws Exception {
        chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        StubHttpServer.Request sent = STUB.lastRequest();
        assertThat(sent.header(AiCredential.HEADER_API_KEY)).isNull();
        assertThat(sent.header(AiCredential.HEADER_BASE_URL)).isNull();
        assertThat(sent.header(AiCredential.HEADER_MODEL)).isNull();
    }

    @Test
    @DisplayName("★ 清空 Key 但留着地址与模型 → 仍发两个头（本地推理服务不要 Key，不能判成没配）")
    void clearedKeyStillForwardsBaseUrlAndModel() throws Exception {
        saveAiConfig(FORWARDED_KEY, "http://127.0.0.1:11434/v1", "qwen2.5", admin);
        assertThat(http.delete("/api/admin/ai-config/api-key", admin).status()).isEqualTo(200);

        chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        StubHttpServer.Request sent = STUB.lastRequest();
        assertThat(sent.header(AiCredential.HEADER_API_KEY)).as("已经清空了").isNull();
        assertThat(sent.header(AiCredential.HEADER_BASE_URL)).isEqualTo("http://127.0.0.1:11434/v1");
        assertThat(sent.header(AiCredential.HEADER_MODEL)).as("vLLM / Ollama 这类就是不要 Key 的").isEqualTo("qwen2.5");
    }

    @Test
    @DisplayName("★ 配了但密文解不开 → 开流前失败：不调 Python、不留消息，也不静默回落系统 Key")
    void undecryptableKeyFailsBeforeStreaming() throws Exception {
        // 造"主密钥换过"的现场：一段合法 base64，但长度不足以容纳 IV(12) + 认证标签(16)
        jdbc.update("UPDATE platform_ai_config SET provider='custom', base_url='https://user-a.example.com/v1', "
                + "chat_model='user-model-a', api_key_cipher='AAAA', api_key_hint='sk-****9999' WHERE id=1");
        long messagesBefore = aliveMessagesOf(SESSION_MINE);

        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);

        // 40006 的 httpStatus 按全项目约定是 200（"纯业务规则冲突"那一档），
        // 所以这里是一条 200 + JSON 的响应。**前端做问答界面时必须先看 Content-Type 再决定要不要当流读** ——
        // 记在这里，因为前端那一步很容易只按 status 判断，然后对着一条 JSON 干等事件。
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":40006");
        assertThat(r.body()).as("文案得告诉用户该干什么").contains("重新填写");
        assertThat(r.header("Content-Type")).as("开流前失败，照旧是 JSON").contains("application/json");

        assertPythonNotCalled();
        assertThat(aliveMessagesOf(SESSION_MINE))
                .as("凭据在写库之前就解不出来，不该留下半轮消息").isEqualTo(messagesBefore);
    }

    @Test
    @DisplayName("历史未批准模型地址在开流前拒绝，不发 Python 请求、不写消息")
    void unapprovedPersistedEndpointFailsBeforeStreaming() throws Exception {
        jdbc.update("UPDATE platform_ai_config SET provider='custom',base_url='http://169.254.169.254/latest/meta-data',chat_model='model' WHERE id=1");
        long messagesBefore = aliveMessagesOf(SESSION_MINE);
        TestHttp.Resp r = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertPythonNotCalled();
        assertThat(aliveMessagesOf(SESSION_MINE)).isEqualTo(messagesBefore);
    }

    @Test
    @DisplayName("旧个人模型与请求伪造头不能覆盖平台配置，且无平台配置时只沿用部署模型")
    void employeePersonalConfigurationAndHeadersAreIgnored() throws Exception {
        jdbc.update("INSERT INTO user_ai_config (id,user_id,provider,base_url,chat_model,api_key_cipher) "
                + "VALUES (9873,2,'custom','http://169.254.169.254/latest/meta-data','personal','AAAA')");
        TestHttp.Resp first = http.postJson("/api/ai/chat", sessionBody(SESSION_MINE, QUESTION), zhangsan,
                Map.of("X-Trace-Id", TRACE_ID, AiCredential.HEADER_API_KEY, "sk-employee-override",
                        AiCredential.HEADER_BASE_URL, "http://169.254.169.254", AiCredential.HEADER_MODEL, "override"));
        assertThat(first.body()).contains("event: done");
        assertThat(STUB.lastRequest().header(AiCredential.HEADER_API_KEY)).isNull();
        assertThat(STUB.lastRequest().header(AiCredential.HEADER_BASE_URL)).isNull();
        assertThat(STUB.lastRequest().header(AiCredential.HEADER_MODEL)).isNull();

        saveAiConfig(FORWARDED_KEY, "https://user-a.example.com/v1", "platform-model", admin);
        TestHttp.Resp second = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);
        assertThat(second.body()).contains("event: done");
        assertThat(STUB.lastRequest().header(AiCredential.HEADER_API_KEY)).isEqualTo(FORWARDED_KEY);
        assertThat(STUB.lastRequest().header(AiCredential.HEADER_MODEL)).isEqualTo("platform-model");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_ai_config WHERE id=9873", Long.class)).isEqualTo(1L);
    }

    @Test
    void malformedPlatformCipherAlsoFailsBeforeStreaming() throws Exception {
        jdbc.update("UPDATE platform_ai_config SET provider='custom',base_url='https://user-a.example.com/v1',"
                + "chat_model='model',api_key_cipher='not-base64%%%secret' WHERE id=1");
        long before = aliveMessagesOf(SESSION_MINE);
        TestHttp.Resp response = chat(sessionBody(SESSION_MINE, QUESTION), zhangsan);
        assertThat(response.body()).contains("\"code\":40006").contains("管理员").doesNotContain("not-base64");
        assertPythonNotCalled();
        assertThat(aliveMessagesOf(SESSION_MINE)).isEqualTo(before);
    }

    private void clearPlatformConfig() {
        jdbc.update("UPDATE platform_ai_config SET provider=NULL,base_url=NULL,chat_model=NULL,"
                + "api_key_cipher=NULL,api_key_hint=NULL,updated_by=NULL WHERE id=1");
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /** 所有请求都带同一个 X-Trace-Id：它是 {@code @AfterEach} 精确清理检索日志的依据 */
    private TestHttp.Resp chat(String json, String token) throws Exception {
        return http.postJson("/api/ai/chat", json, token, Map.of("X-Trace-Id", TRACE_ID));
    }

    /**
     * 走<b>真实接口</b>写一份 AI 配置，而不是直接 INSERT 一行。
     *
     * <p>理由：代传的前提是"库里那份密文能被解回原文"，而那串密文正是这个接口
     * 用 {@code ApiKeyCipher} 加密写进去的。直接 INSERT 一坨假密文，等于把这一跳
     * （加密 → 解密）换成手写的常量 —— 两边一起错也能绿。
     */
    private void saveAiConfig(String apiKey, String baseUrl, String model, String token) throws Exception {
        TestHttp.Resp r = http.putJson("/api/admin/ai-config",
                "{\"provider\":\"custom\",\"baseUrl\":\"" + baseUrl + "\",\"chatModel\":\"" + model
                        + "\",\"apiKey\":\"" + apiKey + "\"}", token);
        assertThat(r.status()).as("保存 AI 配置失败：" + r.body()).isEqualTo(200);
    }

    /** 这条路径<b>不该</b>打 Python（见 {@link #stubCallsBefore}） */
    private void assertPythonNotCalled() {
        assertThat(STUB.requestCount()).as("这条路径不该打 Python").isEqualTo(stubCallsBefore);
    }

    private static String questionBody(String question) {
        return "{\"question\":\"" + question + "\"}";
    }

    private static String sessionBody(long sessionId, String question) {
        return "{\"sessionId\":\"" + sessionId + "\",\"question\":\"" + question + "\"}";
    }

    /** 把 body 里 messageId 的值抹平，用于"逐字节一致"的比对 */
    private static String normalizeMessageId(String body) {
        return MESSAGE_ID.matcher(body).replaceAll("\"messageId\":\"N\"");
    }

    /** 响应体里的事件名序列 */
    private static List<String> eventsOf(String body) {
        return body.lines()
                .filter(line -> line.startsWith("event:"))
                .map(line -> line.substring("event:".length()).trim())
                .toList();
    }

    private static String firstMatch(String body, Pattern pattern) {
        Matcher matcher = pattern.matcher(body);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * TINYINT / INT 列在不同驱动下可能是 Byte / Short / Integer，
     * 统一按 {@code Number} 取整 —— 直接跟 {@code true} 比会随驱动版本变而红。
     */
    private static int intOf(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).intValue();
    }

    /**
     * 本类这次请求写的唯一那行检索日志。
     *
     * <p>键统一转小写：H2 的列标签大小写由连接参数（{@code DATABASE_TO_LOWER}）决定，
     * 不转的话这条断言会随环境变化，而它想断的并不是列名大小写（与
     * {@code InternalCallbackWebTest#logRow} 同款做法）。
     */
    private Map<String, Object> retrievalLogRow() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT trace_id, kb_id, session_id, message_id, question, hit, rejected, "
                        + "segment_ids, latency_ms FROM ai_retrieval_log WHERE trace_id = ?", TRACE_ID);
        assertThat(rows).as("traceId=%s 的检索日志应当恰好有一行", TRACE_ID).hasSize(1);
        Map<String, Object> lower = new LinkedHashMap<>();
        rows.get(0).forEach((key, value) -> lower.put(key.toLowerCase(Locale.ROOT), value));
        return lower;
    }

    /** 这个会话里所有活着的 user 消息正文，按 id 升序 */
    private List<String> userContentsOf(long sessionId) {
        return jdbc.queryForList(
                "SELECT content FROM chat_message WHERE session_id = ? AND role = 'user' AND deleted = 0 "
                        + "ORDER BY id", String.class, sessionId);
    }

    /**
     * 会话里<b>最新那条</b> assistant 消息。
     *
     * <p>不能只用 {@code session_id + role} 查一行：夹具里本来就有 assistant 消息，
     * 加上本轮写进去的那条会命中两行，{@code queryForMap} 会直接抛异常（"期望 1 行得到 2 行"）。
     * 按 id 倒序取第一条 —— 雪花号一定大于夹具里那些小 id。
     */
    private Map<String, Object> latestAssistantOf(long sessionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM chat_message WHERE session_id = ? AND role = 'assistant' AND deleted = 0 "
                        + "ORDER BY id DESC LIMIT 1", sessionId);
        assertThat(rows).as("会话 %s 应当有 assistant 消息", sessionId).isNotEmpty();
        Map<String, Object> lower = new LinkedHashMap<>();
        rows.get(0).forEach((key, value) -> lower.put(key.toLowerCase(Locale.ROOT), value));
        return lower;
    }

    private Long assistantIdOf(long sessionId) {
        return jdbc.queryForObject(
                "SELECT id FROM chat_message WHERE session_id = ? AND role = 'assistant' AND deleted = 0 "
                        + "ORDER BY id DESC LIMIT 1", Long.class, sessionId);
    }

    private Timestamp lastMessageAtOf(long sessionId) {
        return jdbc.queryForObject("SELECT last_message_at FROM chat_session WHERE id = ?",
                Timestamp.class, sessionId);
    }

    private long sessionCount() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM chat_session WHERE deleted = 0", Long.class);
        return n == null ? 0L : n;
    }

    private long aliveMessagesOf(long sessionId) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE session_id = ? AND deleted = 0", Long.class, sessionId);
        return n == null ? 0L : n;
    }

    private String login(String username) throws Exception {
        TestHttp.Resp r = http.postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(r.status()).as("登录失败 " + username + "：" + r.body()).isEqualTo(200);
        Matcher matcher = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(r.body());
        assertThat(matcher.find()).as("登录响应里没有 token：" + r.body()).isTrue();
        return matcher.group(1);
    }
}
