package com.itwangkai.kb.modules.chat;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /api/chat/sessions*} 会话四件套（§3.6.1~3.6.4）与 {@code /api/ai/retrieve}
 * 检索调试（§3.6.6）的真容器 + 真 HTTP 测试（{@code RANDOM_PORT}）。
 *
 * <p><b>为什么不是 MockMvc</b>：这里要断言的是「安全层的过滤器链 + Bean Validation +
 * 会话归属判定 + 手写 SQL 的标量子查询与 COALESCE 排序 + JSON 列的编解码 +
 * 检索时下发的权限过滤条件」叠在一起的结果。MockMvc 绕过过滤器链，
 * "未登录 401" 与"越权 kbId 被忽略后仍是 200 + 空列表"这两类断言会给出虚假的安心感。
 *
 * <p><b>检索调试用真桩</b>：Python（{@code kb-ai}）目录还没建，但这不代表这层没法测。
 * {@link StubHttpServer} 真起一个 HTTP 服务，于是能断言三件联调时最容易出问题的事：
 * <ul>
 *   <li>Java <b>实际发出去</b>的 {@code deptIds} / {@code kbIds} 是什么（这是权限过滤的全部依据）；</li>
 *   <li>可见范围为空时<b>根本不发请求</b>（带着空 {@code kbIds} 下去，对面可能理解成"不过滤"）；</li>
 *   <li>Python 返回错误状态时，前端拿到的是 {@code 40002} 而不是堆栈。</li>
 * </ul>
 *
 * <p><b>夹具</b>见 {@code sql/reset-chat-api.sql}（每个方法前整表重置，理由写在那里）。
 *
 * <p><b>这里证不了的一件事</b>：{@code chat_session.updated_at} 的
 * {@code ON UPDATE CURRENT_TIMESTAMP(3)} —— H2 对它的支持与 MySQL 不一致，
 * "删会话之后它有没有往前走"只能由 {@code tools/verify/chat_api.py} 在真库上验。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Sql(scripts = "classpath:sql/reset-chat-api.sql",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@DisplayName("/api/chat + /api/ai/retrieve：会话归属、软删、JSON 编解码与权限过滤下发")
class ChatApiWebTest {

    private static final String PASSWORD = "admin123456";

    /** 种子用户：zhangsan=2（研发部 1001，祖先是总公司 1000）、lisi=3（人力资源部 1002） */
    private static final long USER_ZHANGSAN = 2L;
    private static final long USER_LISI = 3L;

    /** 夹具会话（见 reset-chat-api.sql） */
    private static final long SESSION_MINE = 9841L;      // 2 条活消息 + 1 条已删消息
    private static final long SESSION_EMPTY = 9842L;     // 没有消息，created_at 排在中间
    private static final long SESSION_REJECTED = 9843L;  // 含一条拒答的 assistant 消息
    private static final long SESSION_OTHERS = 9844L;    // lisi 的
    private static final long SESSION_DELETED = 9845L;   // 已软删
    private static final long SESSION_ABSENT = 9899L;    // 库里不存在

    /** 桩的开关：请求体含这个标记时回 503，用来验 40002 那条路径 */
    private static final String UNAVAILABLE_MARKER = "让桩不可用";

    private static final String RETRIEVE_RESPONSE = """
            {"segments":[
              {"segmentId":"9701","docId":"9601","docTitle":"研发规范 v1",
               "headingPath":"研发规范 > 一、分支策略","pageNo":3,"content":"满一年五天",
               "score":0.83,"vectorScore":0.79,"bm25Score":0.66,"rerankScore":0.91},
              {"segmentId":"9702","docId":"9601","docTitle":"研发规范 v1",
               "headingPath":"研发规范 > 二、发布流程","pageNo":4,"content":"发布流程正文",
               "score":0.51,"vectorScore":0.50,"bm25Score":0.31,"rerankScore":null}
            ],"costMs":312}
            """;

    /**
     * 检索桩。必须是静态的：{@code @DynamicPropertySource} 在容器启动前就要拿到它的地址，
     * 而那是类级别的动作，此时还没有测试实例。
     */
    private static final StubHttpServer STUB = startStub();

    private static StubHttpServer startStub() {
        try {
            return StubHttpServer.start(ChatApiWebTest::respond);
        } catch (IOException e) {
            throw new IllegalStateException("检索桩起不来", e);
        }
    }

    private static StubHttpServer.Answer respond(StubHttpServer.Request request) {
        if (request.body() != null && request.body().contains(UNAVAILABLE_MARKER)) {
            // 模拟 Python 起来了但内部报错：它"答了"，只是答的不是成功
            return StubHttpServer.Answer.status(503);
        }
        return StubHttpServer.Answer.json(RETRIEVE_RESPONSE);
    }

    /**
     * 把 {@code kb.ai.base-url} 指到桩上。
     *
     * <p>压过 {@code application-kbdemo.yml} 里那个 {@code http://127.0.0.1:18000} ——
     * 那个地址只是为了让 {@code RestClientConfig} 的装配校验通过（缺了会启动失败），
     * 从来没打算连通。动态属性源优先级高于配置文件，改了就生效。
     */
    @DynamicPropertySource
    static void aiBaseUrl(DynamicPropertyRegistry registry) {
        registry.add("kb.ai.base-url", STUB::baseUrl);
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
    private String lisi;

    @BeforeEach
    void setUp() throws Exception {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        zhangsan = login("zhangsan");
        lisi = login("lisi");
    }

    /**
     * 自己造的会话自己收。
     *
     * <p>这里清<b>整表</b>而不是按 id 段，理由见 {@code reset-chat-api.sql} 的文件头：
     * 用例创建的会话拿的是雪花 ID，没有固定段可删。这两张表由本类独占，清空是安全的。
     */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM chat_message");
        jdbc.update("DELETE FROM chat_session");
    }

    // ==================================================================
    // 一、认证与参数层
    // ==================================================================

    @Test
    @DisplayName("未登录访问会话列表 → 401 / 10002（安全层先于 MVC）")
    void anonymousListIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions");
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("未登录新建会话 → 401")
    void anonymousCreateIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.postJson("/api/chat/sessions", "{}", Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("未登录读历史消息 / 删会话 / 检索调试 → 全都是 401")
    void anonymousOtherEndpointsAreUnauthorized() throws Exception {
        TestHttp.Resp messages = http.get("/api/chat/sessions/" + SESSION_MINE + "/messages");
        assertThat(messages.status()).as(messages.body()).isEqualTo(401);

        TestHttp.Resp deleted = http.delete("/api/chat/sessions/" + SESSION_MINE, null);
        assertThat(deleted.status()).as(deleted.body()).isEqualTo(401);

        TestHttp.Resp retrieve = http.postJson("/api/ai/retrieve", "{\"question\":\"年假\"}", Map.of());
        assertThat(retrieve.status()).as(retrieve.body()).isEqualTo(401);
    }

    @Test
    @DisplayName("pageSize 超上限 → 400 / 10001（不能指望 maxLimit 静默截断）")
    void pageSizeOverLimitIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions?pageSize=101", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("pageNum 从 1 开始，0 被拒 → 10001")
    void pageNumZeroIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions?pageNum=0", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("会话 ID 不是数字 → 10001（不是 500）")
    void nonNumericSessionIdIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions/abc/messages", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("标题超过 128 个字符 → 10001")
    void titleTooLongIsRejected() throws Exception {
        String title = "长".repeat(129);
        TestHttp.Resp r = http.postJson("/api/chat/sessions",
                "{\"title\":\"" + title + "\"}", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("kbIds 里混进非数字 → 10001（不要等到提问那一刻才发现）")
    void nonNumericKbIdIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/chat/sessions",
                "{\"kbIds\":[\"9002\",\"abc\"]}", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("检索调试：question 是空白 → 10001")
    void blankQuestionIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/ai/retrieve",
                "{\"question\":\"   \"}", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("检索调试：topK 超上限 50 → 10001")
    void topKOverLimitIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/ai/retrieve",
                "{\"question\":\"年假\",\"topK\":51}", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("检索调试：retrievalMode=auto 是合法值，且**原样下发**（由 kb-ai 按能力挑）")
    void retrievalModeAcceptsAutoAndPassesItThrough() throws Exception {
        // 这一条在 2026-10-18 从"auto → 10001"翻过来的：本机 embedding=none 时，
        // 两个旧白名单值（vector / hybrid）都会被 kb-ai 503，调试接口等于没有可用模式。
        // 反向断言（原来那条）见下面的 unknownRetrievalModeIsRejected。
        retrieve("{\"question\":\"年假\",\"retrievalMode\":\"auto\"}");
        assertThat(STUB.lastRequest().body())
                .as("auto 不能在 Java 侧被解释成具体模式 —— 谁有能力谁挑（待定项 ⑮）")
                .contains("\"retrievalMode\":\"auto\"");
    }

    @Test
    @DisplayName("检索调试：认不出的 retrievalMode → 10001（收 auto 不等于什么都收）")
    void unknownRetrievalModeIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/ai/retrieve",
                "{\"question\":\"年假\",\"retrievalMode\":\"bm25-only\"}", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(r.body()).contains("auto、vector 或 hybrid");
    }

    // ==================================================================
    // 二、新建会话（§3.6.1）
    // ==================================================================

    @Test
    @DisplayName("不传标题 → 默认「新会话」，createdAt 取自库里那一行")
    void createUsesDefaultTitle() throws Exception {
        TestHttp.Resp r = http.postJson("/api/chat/sessions", "{}", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"title\":\"新会话\"");
        assertThat(r.body()).as("createdAt 必须是数据库填的那个时间，回读一次就是为了它")
                .containsPattern("\"createdAt\":\"\\d{4}-\\d{2}-\\d{2}T");

        long sessionId = Long.parseLong(firstValue(r, "sessionId"));
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT user_id, title, kb_ids, last_message_at FROM chat_session WHERE id = ?",
                sessionId);
        assertThat(row.get("user_id")).isEqualTo(USER_ZHANGSAN);
        assertThat(row.get("title")).isEqualTo("新会话");
        assertThat(row.get("kb_ids")).as("没传 kbIds → NULL，不是空数组").isNull();
        assertThat(row.get("last_message_at")).as("刚建的会话还没有消息").isNull();
    }

    @Test
    @DisplayName("kbIds 去重 + 归一化（09002 → 9002）后落库为 JSON 数组")
    void createNormalizesKbIds() throws Exception {
        TestHttp.Resp r = http.postJson("/api/chat/sessions",
                "{\"title\":\"范围限定\",\"kbIds\":[\"9002\",\"9002\",\"09002\",\"9004\"]}",
                zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);

        long sessionId = Long.parseLong(firstValue(r, "sessionId"));
        assertThat(kbIdsOf(sessionId))
                .as("去重 + 前导零归一 + 保持原顺序")
                .isEqualTo("[\"9002\",\"9004\"]");
    }

    @Test
    @DisplayName("kbIds 传空数组 → 同样落 NULL（不留第二种表示）")
    void createWithEmptyKbIdsStoresNull() throws Exception {
        TestHttp.Resp r = http.postJson("/api/chat/sessions", "{\"kbIds\":[]}", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(kbIdsOf(Long.parseLong(firstValue(r, "sessionId")))).isNull();
    }

    @Test
    @DisplayName("新建的会话立刻出现在列表里，total 加一")
    void createdSessionShowsUpInList() throws Exception {
        TestHttp.Resp created = http.postJson("/api/chat/sessions",
                "{\"title\":\"CHATAPI 新建的\"}", zhangsan, Map.of());
        String sessionId = firstValue(created, "sessionId");

        TestHttp.Resp list = http.get("/api/chat/sessions", zhangsan);
        assertThat(sessionIds(list.body())).contains(sessionId);
        assertThat(totalOf(list.body())).isEqualTo(4);
    }

    // ==================================================================
    // 三、会话列表（§3.6.2）
    // ==================================================================

    @Test
    @DisplayName("★ 只返回本人的会话：别人的 9844 与已软删的 9845 都不出现")
    void listReturnsOnlyOwnAliveSessions() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(totalOf(r.body())).isEqualTo(3);
        assertThat(sessionIds(r.body())).containsExactly("9841", "9842", "9843");
        assertThat(r.body()).as("别人的会话绝不能出现").doesNotContain("\"9844\"");
        assertThat(r.body()).as("软删的会话等于不存在").doesNotContain("\"9845\"");
    }

    @Test
    @DisplayName("★ 排序按 COALESCE(last_message_at, created_at)：空会话不因 NULL 沉底")
    void listOrdersByLastActivityNotByNull() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions", zhangsan);
        // 9841 最后活动 02-05、9842 没有消息但创建于 02-04、9843 最后活动 02-03。
        // 若排序直接用 last_message_at，9842 的 NULL 会被排到末尾（MySQL）或最前（H2），
        // 得到的顺序 9841,9843,9842 或 9842,9841,9843 —— 两种都不是期望值。
        assertThat(sessionIds(r.body())).containsExactly("9841", "9842", "9843");
    }

    @Test
    @DisplayName("lisi 只看到自己的 9844（证明归属过滤真的在 SQL 里，不是前端过滤）")
    void listIsScopedPerUser() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions", lisi);
        assertThat(totalOf(r.body())).isEqualTo(1);
        assertThat(sessionIds(r.body())).containsExactly("9844");
        assertThat(jdbc.queryForObject("SELECT user_id FROM chat_session WHERE id = ?",
                Long.class, SESSION_OTHERS)).as("9844 确实是 lisi 的").isEqualTo(USER_LISI);
    }

    @Test
    @DisplayName("messageCount 现算，且不含已软删的消息（9841 挂着一条 deleted=1 的）")
    void messageCountExcludesDeletedMessages() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions", zhangsan);
        assertThat(countOf(r.body(), "\"messageCount\":2"))
                .as("9841 与 9843 各 2 条；9841 那条 9854 已软删，不能算进去：" + r.body())
                .isEqualTo(2);
        assertThat(r.body()).contains("\"messageCount\":0");
        assertThat(r.body()).as("没有消息的会话 lastMessageAt 如实回传 null，不拿 createdAt 顶替")
                .contains("\"lastMessageAt\":null");
    }

    @Test
    @DisplayName("翻页不重不漏（pageSize=2 → 两条 + 一条）")
    void paginationDoesNotSkipOrRepeat() throws Exception {
        TestHttp.Resp page1 = http.get("/api/chat/sessions?pageSize=2", zhangsan);
        assertThat(sessionIds(page1.body())).containsExactly("9841", "9842");
        assertThat(totalOf(page1.body())).isEqualTo(3);

        TestHttp.Resp page2 = http.get("/api/chat/sessions?pageSize=2&pageNum=2", zhangsan);
        assertThat(sessionIds(page2.body())).containsExactly("9843");
        assertThat(totalOf(page2.body())).isEqualTo(3);
    }

    // ==================================================================
    // 四、历史消息（§3.6.3）
    // ==================================================================

    @Test
    @DisplayName("按时间正序返回，已软删的消息不出现")
    void messagesAreAscendingAndSkipDeleted() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions/" + SESSION_MINE + "/messages", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(messageIds(r.body())).containsExactly("9851", "9852");
        assertThat(r.body()).as("软删的消息不该出现在历史里").doesNotContain("这条消息已经被删掉了");
    }

    @Test
    @DisplayName("citations 被反序列化成真正的数组（不是一串转义过的文本）")
    void citationsAreDeserializedIntoArray() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions/" + SESSION_MINE + "/messages", zhangsan);
        assertThat(r.body()).as("是数组里带字段的对象，而不是 JSON 字符串")
                .contains("\"citations\":[{")
                .contains("\"index\":1")
                .contains("\"docTitle\":\"研发规范 v1\"")
                .contains("\"pageNo\":3")
                .contains("\"segmentId\":\"9701\"");
    }

    @Test
    @DisplayName("user 消息没有 citations、没有 latencyMs；assistant 消息两者都有")
    void userAndAssistantMessagesAreShapedDifferently() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions/" + SESSION_MINE + "/messages", zhangsan);
        assertThat(r.body()).contains("\"role\":\"user\"").contains("\"role\":\"assistant\"");
        assertThat(r.body()).as("user 消息不该凭空有个耗时").contains("\"latencyMs\":null");
        assertThat(r.body()).contains("\"latencyMs\":2410");
        assertThat(countOf(r.body(), "\"citations\":null"))
                .as("9851 是 user 消息，只有它的 citations 是 null：" + r.body())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("rejected 的 1/0 映射成 true/false")
    void rejectedFlagIsMapped() throws Exception {
        TestHttp.Resp r = http.get("/api/chat/sessions/" + SESSION_REJECTED + "/messages", zhangsan);
        assertThat(messageIds(r.body())).containsExactly("9853", "9856");
        assertThat(r.body()).contains("\"rejected\":true").contains("\"rejected\":false");
        assertThat(r.body()).contains("\"latencyMs\":860");
    }

    @Test
    @DisplayName("别人的会话 → 403 / 10003；本人在自己会话上 200")
    void messagesOfOthersSessionIsForbidden() throws Exception {
        TestHttp.Resp forbidden = http.get("/api/chat/sessions/" + SESSION_OTHERS + "/messages", zhangsan);
        assertThat(forbidden.status()).as(forbidden.body()).isEqualTo(403);
        assertThat(forbidden.body()).contains("\"code\":10003");

        TestHttp.Resp allowed = http.get("/api/chat/sessions/" + SESSION_OTHERS + "/messages", lisi);
        assertThat(allowed.status()).as(allowed.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("不存在的会话 → 404 / 10004；已软删的会话等同于不存在")
    void messagesOfUnknownOrDeletedSessionIsNotFound() throws Exception {
        TestHttp.Resp absent = http.get("/api/chat/sessions/" + SESSION_ABSENT + "/messages", zhangsan);
        assertThat(absent.status()).as(absent.body()).isEqualTo(404);
        assertThat(absent.body()).contains("\"code\":10004");

        TestHttp.Resp deleted = http.get("/api/chat/sessions/" + SESSION_DELETED + "/messages", zhangsan);
        assertThat(deleted.status()).as(deleted.body()).isEqualTo(404);
        assertThat(deleted.body()).contains("\"code\":10004");
    }

    // ==================================================================
    // 五、删除会话（§3.6.4）
    // ==================================================================

    @Test
    @DisplayName("★ 删会话：会话与消息一起软删，列表少一条，再删一次是 404")
    void deleteSoftDeletesSessionAndMessages() throws Exception {
        assertThat(aliveMessagesOf(SESSION_MINE)).isEqualTo(2);

        TestHttp.Resp r = http.delete("/api/chat/sessions/" + SESSION_MINE, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");

        assertThat(sessionDeletedFlag(SESSION_MINE)).as("会话被软删").isEqualTo(1);
        assertThat(aliveMessagesOf(SESSION_MINE)).as("消息要一起软删，否则删会话等于没删").isZero();

        TestHttp.Resp list = http.get("/api/chat/sessions", zhangsan);
        assertThat(totalOf(list.body())).isEqualTo(2);
        assertThat(sessionIds(list.body())).containsExactly("9842", "9843");

        TestHttp.Resp again = http.delete("/api/chat/sessions/" + SESSION_MINE, zhangsan);
        assertThat(again.status()).as("已删会话 = 不存在").isEqualTo(404);
        assertThat(again.body()).contains("\"code\":10004");
    }

    @Test
    @DisplayName("★ 删别人的会话 → 403 / 10003，且一列都没动")
    void deleteOthersSessionIsForbidden() throws Exception {
        TestHttp.Resp r = http.delete("/api/chat/sessions/" + SESSION_OTHERS, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(sessionDeletedFlag(SESSION_OTHERS)).as("拒绝必须是真拒绝").isZero();
    }

    @Test
    @DisplayName("删不存在的会话 → 404 / 10004")
    void deleteUnknownSessionIsNotFound() throws Exception {
        TestHttp.Resp r = http.delete("/api/chat/sessions/" + SESSION_ABSENT, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    // ==================================================================
    // 六、检索调试（§3.6.6 + §4.2）
    // ==================================================================

    @Test
    @DisplayName("★ 下发的是权限过滤后的集合：deptIds = 自身 + 祖先，kbIds = 全部可见库")
    void retrieveSendsPermissionFilters() throws Exception {
        int before = STUB.requestCount();
        TestHttp.Resp r = retrieve("{\"question\":\"年假怎么算\"}");
        assertThat(STUB.requestCount()).as("应该恰好向 Python 发一次").isEqualTo(before + 1);

        StubHttpServer.Request sent = STUB.lastRequest();
        assertThat(sent.method()).isEqualTo("POST");
        assertThat(sent.path()).isEqualTo("/ai/retrieve");
        assertThat(sent.body()).as("zhangsan 在研发部 1001，祖先是总公司 1000")
                .contains("\"deptIds\":[\"1001\",\"1000\"]");
        assertThat(sent.body()).as("可见库 = INTERNAL 9001 + 自己的 9002 + 授给 1000 的 9004")
                .contains("\"kbIds\":[\"9001\",\"9002\",\"9004\"]");

        assertThat(r.body()).contains("\"segmentId\":\"9701\"");
        assertThat(r.body()).contains("\"content\":\"满一年五天\"");
        assertThat(r.body()).contains("\"costMs\":312");
        assertThat(r.body())
                .as("filterSummary 回显的必须是真正下发的值，不是调用方传来的值")
                .contains("\"filterSummary\":{\"deptIds\":[\"1001\",\"1000\"],"
                        + "\"kbIds\":[\"9001\",\"9002\",\"9004\"]}");
    }

    @Test
    @DisplayName("默认值：topK=10、retrievalMode=auto、enableRerank=false，question 先 trim")
    void retrieveDefaultsAreApplied() throws Exception {
        int before = STUB.requestCount();
        retrieve("{\"question\":\"  年假怎么算  \"}");
        assertThat(STUB.requestCount()).isEqualTo(before + 1);

        String body = STUB.lastRequest().body();
        assertThat(body).contains("\"topK\":10");
        assertThat(body).as("默认 auto（与 §3.6.5 一致；原先是 hybrid，见 ChatProxyServiceImpl 的更正）")
                .contains("\"retrievalMode\":\"auto\"");
        assertThat(body).contains("\"enableRerank\":false");
        assertThat(body).as("问题要 trim 之后再发下去").contains("\"question\":\"年假怎么算\"");
    }

    @Test
    @DisplayName("★ 越权 kbId 被忽略：交集为空 → 短路，一个请求都不发给 Python")
    void forbiddenKbIdIsIgnoredAndShortCircuits() throws Exception {
        int before = STUB.requestCount();

        TestHttp.Resp r = retrieve("{\"question\":\"人事制度\",\"kbIds\":[\"9003\"]}");

        assertThat(r.status()).as("对抗测试要求 200 + 空列表，不是 403：" + r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"segments\":[]");
        assertThat(r.body()).as("过滤条件要如实回显为空").contains("\"kbIds\":[]");
        assertThat(STUB.requestCount())
                .as("绝不能带着空 kbIds 去问 Python —— 对面可能理解成'不过滤'")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("部分越权：kbIds 只保留可见的那部分，越权的静默丢掉")
    void partiallyForbiddenKbIdsAreDropped() throws Exception {
        int before = STUB.requestCount();
        TestHttp.Resp r = retrieve("{\"question\":\"年假\",\"kbIds\":[\"9002\",\"9003\"]}");
        assertThat(STUB.requestCount()).isEqualTo(before + 1);

        assertThat(STUB.lastRequest().body()).contains("\"kbIds\":[\"9002\"]");
        assertThat(r.body()).contains("\"filterSummary\":{\"deptIds\":[\"1001\",\"1000\"],"
                + "\"kbIds\":[\"9002\"]}");
    }

    @Test
    @DisplayName("★ 分数投影：默认不返回分项分，开关打开才有")
    void scoreProjectionHonoursFlags() throws Exception {
        TestHttp.Resp byDefault = retrieve("{\"question\":\"年假\"}");
        assertThat(byDefault.body())
                .as("默认 withVectorScore=false，这个字段该是 null：" + byDefault.body())
                .contains("\"vectorScore\":null");
        assertThat(byDefault.body()).contains("\"bm25Score\":null");
        assertThat(byDefault.body()).as("score / rerankScore 不受开关影响")
                .contains("\"score\":0.83")
                .contains("\"rerankScore\":0.91");

        TestHttp.Resp withScores = retrieve(
                "{\"question\":\"年假\",\"withVectorScore\":true,\"withBm25Score\":true}");
        assertThat(withScores.body()).contains("\"vectorScore\":0.79").contains("\"bm25Score\":0.66");
        assertThat(withScores.body()).as("桩给的 null 要原样透传，不能变成 0")
                .contains("\"rerankScore\":null");
    }

    @Test
    @DisplayName("Python 答了错误状态 → 200 + 40002（不把技术细节抛给前端）")
    void pythonFailureIsTranslatedTo40002() throws Exception {
        TestHttp.Resp r = retrieve("{\"question\":\"" + UNAVAILABLE_MARKER + "\"}");
        assertThat(r.body()).contains("\"code\":40002");
        assertThat(r.body()).contains("知识库服务暂不可用");
    }

    @Test
    @DisplayName("过滤条件按人算：lisi 拿到的是自己的部门与库")
    void filtersArePerUser() throws Exception {
        TestHttp.Resp r = retrieve("{\"question\":\"年假\"}", lisi);
        assertThat(r.body()).contains("\"deptIds\":[\"1002\",\"1000\"]");
        assertThat(r.body()).contains("\"kbIds\":[\"9001\",\"9003\",\"9004\"]");
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /** 发一次检索调试请求（zhangsan），并断言 HTTP 层是 200 */
    private TestHttp.Resp retrieve(String json) throws Exception {
        return retrieve(json, zhangsan);
    }

    private TestHttp.Resp retrieve(String json, String token) throws Exception {
        TestHttp.Resp r = http.postJson("/api/ai/retrieve", json, token, Map.of());
        assertThat(r.status()).as("检索调试的 HTTP 层应当是 200（业务失败走 code）：" + r.body())
                .isEqualTo(200);
        return r;
    }

    /**
     * 取响应体里第一个 {@code "key":"value"} 的 value。
     *
     * <p>与 {@code DocApiWebTest} / {@code KbCrudWebTest} 里那个同款：Boot 4 带的是 Jackson 3
     * （包名与 Jackson 2 不同），为几个断言引它不值当，而且 {@code TestHttp} 的既定风格
     * 就是"body 不做解析，直接搜字符串"。
     */
    private static String firstValue(TestHttp.Resp r, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(r.body());
        assertThat(m.find()).as("响应里没有 " + key + "：" + r.body()).isTrue();
        return m.group(1);
    }

    /** 取数字字段（{@code total} 这类） */
    private static long totalOf(String body) {
        Matcher m = Pattern.compile("\"total\"\\s*:\\s*(\\d+)").matcher(body);
        assertThat(m.find()).as("响应里没有 total：" + body).isTrue();
        return Long.parseLong(m.group(1));
    }

    /** 按出现顺序取列表里的 {@code sessionId}（正则要求引号包着数字，不会误命中别的字段） */
    private static List<String> sessionIds(String body) {
        return quotedNumbers(body, "sessionId");
    }

    private static List<String> messageIds(String body) {
        return quotedNumbers(body, "messageId");
    }

    private static List<String> quotedNumbers(String body, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"(\\d+)\"").matcher(body);
        List<String> ids = new ArrayList<>();
        while (m.find()) {
            ids.add(m.group(1));
        }
        assertThat(ids).as("一条 " + key + " 都没取到，是不是过滤条件写错了？" + body).isNotEmpty();
        return ids;
    }

    /** 某个子串在响应体里出现了几次。用来断言"这一条是 null、那一条不是"这类逐行差异 */
    private static int countOf(String body, String needle) {
        int count = 0;
        int index = 0;
        while ((index = body.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private String kbIdsOf(long sessionId) {
        return jdbc.queryForObject("SELECT kb_ids FROM chat_session WHERE id = ?",
                String.class, sessionId);
    }

    private int sessionDeletedFlag(long sessionId) {
        return jdbc.queryForObject("SELECT deleted FROM chat_session WHERE id = ?",
                Integer.class, sessionId);
    }

    private long aliveMessagesOf(long sessionId) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE session_id = ? AND deleted = 0",
                Long.class, sessionId);
        return n == null ? 0L : n;
    }

    private String login(String username) throws Exception {
        TestHttp.Resp r = http.postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(r.status()).as("登录失败 " + username + "：" + r.body()).isEqualTo(200);
        return firstValue(r, "token");
    }
}
