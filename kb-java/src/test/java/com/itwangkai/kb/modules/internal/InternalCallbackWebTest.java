package com.itwangkai.kb.modules.internal;

import com.itwangkai.kb.security.InternalTokenFilter;
import com.itwangkai.kb.security.TestHttp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 内部回调 {@code #36} / {@code #37} 的真容器 + 真 HTTP 测试（{@code RANDOM_PORT}）。
 *
 * <p>为什么不是 MockMvc：要断言的是「安全层的闸门 + Bean Validation + 状态机 + 手写 SQL 的
 * 条件更新 + H2 里真实落库的那一行」叠加后的结果。MockMvc 绕过了过滤器链，
 * 于是"没带内部令牌会怎样"这类断言会给出虚假的安心感（其实 {@code InternalTokenWebTest}
 * 已经在真容器里管这一段，这里不重复）。
 *
 * <p>库是 H2 内存库（{@code kbdemo} profile）。回调靶子是 {@code kb_id = 9099}
 * 这个不存在的知识库上的四行文档 —— 为什么不挂在真实种子库上，见
 * {@code sql/reset-doc-callback.sql} 的文件头。
 *
 * <p><b>这里证不了的两件事，别把绿色当成"全对"：</b>
 * <ol>
 *   <li>{@code ON UPDATE CURRENT_TIMESTAMP} —— H2 对它的支持与 MySQL 不一致，
 *       所以"改了状态之后 {@code kb_doc.updated_at} 有没有往前走"不在这里断言，
 *       由 {@code tools/verify/internal_gate.py} 在真库上验。</li>
 *   <li>MySQL 的 {@code JSON} 列真的收得下序列化出来的数组 —— 本 profile 里
 *       {@code segment_ids} 退化成 {@code VARCHAR}，所以这里断的是"服务层序列化的结果
 *       就是这串字符"，列类型兼容性同样由真库脚本验。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Sql(scripts = "classpath:sql/reset-doc-callback.sql",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@DisplayName("内部回调：#36 状态机与幂等、#37 检索日志落库")
class InternalCallbackWebTest {

    /** 必须与 {@code application-kbdemo.yml} 里的 kb.internal.token 一致 */
    private static final String TOKEN = "kb-platform-test-only-internal-token-0123456789";

    private static final String INGEST = "/internal/ai/callback/ingest";

    private static final String RETRIEVAL_LOG = "/internal/ai/callback/retrieval-log";

    /** 靶子：PENDING v1 —— 用来走正常前进 */
    private static final long DOC_PENDING_V1 = 9811L;

    /** 靶子：PENDING v2 —— 用来验版本判据 */
    private static final long DOC_PENDING_V2 = 9812L;

    /** 靶子：EMBEDDING v1 且带残留 error_message —— 用来验"成功推进时清掉失败原因" */
    private static final long DOC_EMBEDDING = 9813L;

    /** 靶子：READY v1 —— 终态，用来验"迟到的回调不能把它打回去" */
    private static final long DOC_READY = 9814L;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcTemplate jdbc;

    private TestHttp http;

    @BeforeEach
    void setUp() {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
    }

    /**
     * 用例自己造的数据自己收。
     *
     * <p>H2 是内存库、测试 JVM 退出就没了，严格说清不清都一样。留着它是因为两点：
     * 一是被删掉的现场会让"某个断言到底是自己跑出来的、还是吃了上一个用例的残留"
     * 变得不可判断；二是{@code kb_id = 9099} 这一段本来就是本类独占的（见
     * {@code reset-doc-callback.sql}），删掉不影响任何其它测试。
     */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM kb_doc WHERE id >= 9810 AND id < 9820");
        jdbc.update("DELETE FROM ai_retrieval_log");
    }

    // =====================================================================
    // 一、状态机正常前进
    // =====================================================================

    @Test
    @DisplayName("PENDING → PARSING：写库成功，accepted/applied 都为 true 且 reason 为空")
    void pendingToParsingIsApplied() throws Exception {
        Map<String, Object> data = data(ingest(docBody(DOC_PENDING_V1, "PARSING", 1)));

        assertThat(data.get("accepted")).isEqualTo(true);
        assertThat(data.get("applied")).isEqualTo(true);
        assertThat(data.get("reason")).as("成功时 reason 必须是 null，否则 Python 分不清成功与跳过")
                .isNull();
        assertThat(docStatus(DOC_PENDING_V1)).isEqualTo("PARSING");
        assertThat(docIndexVersion(DOC_PENDING_V1)).as("回调不该改 index_version，它由 Java 侧决定")
                .isEqualTo(1);
        assertThat(docChunkCount(DOC_PENDING_V1)).as("这次没报切片数，原来的值不能被抹成 0")
                .isEqualTo(0);
    }

    @Test
    @DisplayName("PARSING → EMBEDDING → READY：chunkCount 逐步上报，最终落到 READY")
    void fullChainReachesReady() throws Exception {
        Map<String, Object> toEmbedding = docBody(DOC_PENDING_V1, "EMBEDDING", 1);
        toEmbedding.put("chunkCount", 7);
        assertThat(data(ingest(toEmbedding)).get("applied")).isEqualTo(true);
        assertThat(docChunkCount(DOC_PENDING_V1)).isEqualTo(7);

        Map<String, Object> toReady = docBody(DOC_PENDING_V1, "READY", 1);
        toReady.put("chunkCount", 12);
        assertThat(data(ingest(toReady)).get("applied")).isEqualTo(true);

        assertThat(docStatus(DOC_PENDING_V1)).isEqualTo("READY");
        assertThat(docChunkCount(DOC_PENDING_V1)).isEqualTo(12);
    }

    @Test
    @DisplayName("★ 成功推进时把 error_message 清干净（残留会显示成「READY 的文档挂着解析失败」）")
    void successClearsStaleErrorMessage() throws Exception {
        assertThat(docErrorMessage(DOC_EMBEDDING)).as("前置条件：这一行有残留的失败原因")
                .isEqualTo("上次失败：解析超时");

        Map<String, Object> toReady = docBody(DOC_EMBEDDING, "READY", 1);
        toReady.put("chunkCount", 9);
        // 【这条 errorMessage 是刻意塞的】§3.7.1 只在 FAILED 时要求带它，读到 READY 就说明
        // 调用方多带了 —— 服务层必须**忽略并清空**，而不能"原样写进去"。
        // 不塞它的话，这个用例只能验到"没传值时没被写坏"，验不到"传了值也不写"，
        // 而后者才是真正的判据（实测：第一版没塞，把 pass-through 的变异跑成了绿的）。
        toReady.put("errorMessage", "这条不该被写进 READY 的文档");
        assertThat(data(ingest(toReady)).get("applied")).isEqualTo(true);

        assertThat(docStatus(DOC_EMBEDDING)).isEqualTo("READY");
        assertThat(docErrorMessage(DOC_EMBEDDING))
                .as("非 FAILED 的流转必须把 error_message 置空，且不采纳请求里带来的值")
                .isNull();
    }

    @Test
    @DisplayName("FAILED：写入失败原因，且不带 chunkCount 时保留原来的切片数")
    void failedWritesMessageAndKeepsChunkCount() throws Exception {
        Map<String, Object> body = docBody(DOC_EMBEDDING, "FAILED", 1);
        body.put("errorMessage", "向量库写入失败：connection reset");

        assertThat(data(ingest(body)).get("applied")).isEqualTo(true);

        assertThat(docStatus(DOC_EMBEDDING)).isEqualTo("FAILED");
        assertThat(docErrorMessage(DOC_EMBEDDING)).isEqualTo("向量库写入失败：connection reset");
        assertThat(docChunkCount(DOC_EMBEDDING))
                .as("FAILED 回调没带 chunkCount，累加起来的 7 不能被写成 0")
                .isEqualTo(7);
    }

    @Test
    @DisplayName("超长 errorMessage 截断到 512 而不是让整条回调失败")
    void overlongErrorMessageIsTruncated() throws Exception {
        Map<String, Object> body = docBody(DOC_EMBEDDING, "FAILED", 1);
        body.put("errorMessage", "错".repeat(1000));

        assertThat(data(ingest(body)).get("applied")).as("截断后仍应写库成功").isEqualTo(true);

        assertThat(docErrorMessage(DOC_EMBEDDING)).hasSize(512);
        assertThat(docStatus(DOC_EMBEDDING)).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("status=FAILED 却不带 errorMessage：10001 + HTTP 400，状态不动")
    void failedWithoutMessageIsRejected() throws Exception {
        TestHttp.Resp resp = ingest(docBody(DOC_EMBEDDING, "FAILED", 1));

        assertThat(resp.status()).isEqualTo(400);
        assertThat(ingestCode(resp)).isEqualTo(10001);
        assertThat(docStatus(DOC_EMBEDDING)).as("被拒的回调不能有任何副作用").isEqualTo("EMBEDDING");
    }

    // =====================================================================
    // 二、非法流转 / 乱序覆盖
    // =====================================================================

    @Test
    @DisplayName("★ 终态 READY 不被 FAILED 覆盖（已能检索的文档不该因为一条迟到上报变成不可用）")
    void readyIsNotOverwrittenByFailed() throws Exception {
        Map<String, Object> body = docBody(DOC_READY, "FAILED", 1);
        body.put("errorMessage", "上一版索引删不掉");

        Map<String, Object> data = data(ingest(body));

        assertThat(data.get("accepted")).as("受理但不生效：重发也不会有别的结果").isEqualTo(true);
        assertThat(data.get("applied")).isEqualTo(false);
        assertThat(data.get("reason")).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(docStatus(DOC_READY)).isEqualTo("READY");
        assertThat(docErrorMessage(DOC_READY)).isNull();
    }

    @Test
    @DisplayName("★ 乱序回调不能把状态打回去（READY/EMBEDDING 收到迟到的 PARSING）")
    void laterStateIsNotPushedBack() throws Exception {
        Map<String, Object> lateParsingOnReady = data(ingest(docBody(DOC_READY, "PARSING", 1)));
        Map<String, Object> lateParsingOnEmbedding = data(ingest(docBody(DOC_EMBEDDING, "PARSING", 1)));

        assertThat(lateParsingOnReady.get("reason")).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(lateParsingOnEmbedding.get("reason")).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(docStatus(DOC_READY)).as("前端的进度条会被这种覆盖弄得来回跳").isEqualTo("READY");
        assertThat(docStatus(DOC_EMBEDDING)).isEqualTo("EMBEDDING");
    }

    @Test
    @DisplayName("回调不能把文档打回 PENDING（PENDING 的含义是「任务还没投出去」）")
    void callbackCannotPushBackToPending() throws Exception {
        Map<String, Object> data = data(ingest(docBody(DOC_EMBEDDING, "PENDING", 1)));

        assertThat(data.get("reason")).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(docStatus(DOC_EMBEDDING)).isEqualTo("EMBEDDING");
    }

    // =====================================================================
    // 三、幂等与版本判据
    // =====================================================================

    @Test
    @DisplayName("★ 重复回调：受理 (accepted=true) 但不重复流转 —— 连 chunkCount 都不会被改写")
    void duplicateCallbackIsIdempotent() throws Exception {
        Map<String, Object> first = docBody(DOC_PENDING_V1, "PARSING", 1);
        first.put("chunkCount", 3);
        assertThat(data(ingest(first)).get("applied")).isEqualTo(true);
        assertThat(docChunkCount(DOC_PENDING_V1)).isEqualTo(3);

        Map<String, Object> second = docBody(DOC_PENDING_V1, "PARSING", 1);
        second.put("chunkCount", 99);
        Map<String, Object> data = data(ingest(second));

        assertThat(data.get("accepted")).as("文档 §3.7.1：重复回调返回 accepted: true").isEqualTo(true);
        assertThat(data.get("applied")).isEqualTo(false);
        assertThat(data.get("reason")).isEqualTo("DUPLICATE");
        assertThat(docChunkCount(DOC_PENDING_V1))
                .as("这是「不重复流转」唯一可观测的证据：重复那条带的 99 不能被写进去")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("旧版本回调丢弃：STALE_VERSION（当前 v2，回调带 v1）")
    void staleVersionIsDropped() throws Exception {
        Map<String, Object> data = data(ingest(docBody(DOC_PENDING_V2, "PARSING", 1)));

        assertThat(data.get("accepted")).isEqualTo(true);
        assertThat(data.get("applied")).isEqualTo(false);
        assertThat(data.get("reason")).isEqualTo("STALE_VERSION");
        assertThat(docStatus(DOC_PENDING_V2)).isEqualTo("PENDING");
        assertThat(docIndexVersion(DOC_PENDING_V2)).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 更新版本也丢弃：UNKNOWN_VERSION（index_version 只由 Java 侧决定，凭空出现说明有 bug）")
    void futureVersionIsDropped() throws Exception {
        Map<String, Object> data = data(ingest(docBody(DOC_PENDING_V1, "PARSING", 3)));

        assertThat(data.get("accepted")).isEqualTo(true);
        assertThat(data.get("applied")).isEqualTo(false);
        assertThat(data.get("reason")).isEqualTo("UNKNOWN_VERSION");
        assertThat(docStatus(DOC_PENDING_V1)).isEqualTo("PENDING");
        assertThat(docIndexVersion(DOC_PENDING_V1))
                .as("顺手接受一个野生版本号，会把 bug 静默变成脏数据")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("版本不符优先于「状态相同」：PENDING v1 收到 PENDING v2 报的是版本原因，不是 DUPLICATE")
    void versionIsCheckedBeforeStatusEquality() throws Exception {
        Map<String, Object> data = data(ingest(docBody(DOC_PENDING_V1, "PENDING", 2)));

        assertThat(data.get("reason"))
                .as("两条结论都是「丢弃」，但原因不同 —— 排查时要能分清是「上一版迟到」还是「这一版重复」")
                .isEqualTo("UNKNOWN_VERSION");
    }

    // =====================================================================
    // 四、找不到 / 参数不合法
    // =====================================================================

    @Test
    @DisplayName("docId 不存在：HTTP 200 + code 0，但 accepted=false 且说明原因（不走 4xx）")
    void unknownDocIsNotAccepted() throws Exception {
        TestHttp.Resp resp = ingest(docBody(999_999L, "PARSING", 1));

        assertThat(resp.status()).as("走 4xx 会让 Python 的 HTTP 客户端抛异常，那条路径上什么都做不了")
                .isEqualTo(200);
        assertThat(ingestCode(resp)).isEqualTo(0);
        Map<String, Object> data = data(resp);
        assertThat(data.get("accepted")).isEqualTo(false);
        assertThat(data.get("applied")).isEqualTo(false);
        assertThat(data.get("reason")).isEqualTo("DOC_NOT_FOUND");
    }

    @Test
    @DisplayName("已逻辑删除的文档等同不存在（selectById 的逻辑删除条件真的生效）")
    void logicallyDeletedDocIsNotFound() throws Exception {
        jdbc.update("UPDATE kb_doc SET deleted = 1 WHERE id = ?", DOC_PENDING_V1);

        Map<String, Object> data = data(ingest(docBody(DOC_PENDING_V1, "PARSING", 1)));

        assertThat(data.get("reason")).isEqualTo("DOC_NOT_FOUND");
        assertThat(docStatus(DOC_PENDING_V1)).as("被删的文档不该还能被回调改").isEqualTo("PENDING");
    }

    @Test
    @DisplayName("认不出的 status：10001 + HTTP 400（Python 传了契约外的值）")
    void unknownStatusIsRejected() throws Exception {
        TestHttp.Resp resp = ingest(docBody(DOC_PENDING_V1, "DONE", 1));

        assertThat(resp.status()).isEqualTo(400);
        assertThat(ingestCode(resp)).isEqualTo(10001);
        assertThat(resp.body()).contains("DONE");
    }

    @Test
    @DisplayName("docId 不是数字：10001 + HTTP 400，而不是 500「系统繁忙」")
    void nonNumericDocIdIsRejectedAsParamError() throws Exception {
        Map<String, Object> body = docBody(DOC_PENDING_V1, "PARSING", 1);
        body.put("docId", "not-a-number");

        TestHttp.Resp resp = ingest(body);

        assertThat(resp.status()).isEqualTo(400);
        assertThat(ingestCode(resp)).isEqualTo(10001);
    }

    @Test
    @DisplayName("缺必填字段（空请求体）：10001 + HTTP 400")
    void missingRequiredFieldsAreRejected() throws Exception {
        TestHttp.Resp resp = ingest(new LinkedHashMap<>());

        assertThat(resp.status()).isEqualTo(400);
        assertThat(ingestCode(resp)).isEqualTo(10001);
    }

    @Test
    @DisplayName("indexVersion = 0：10001（kb_doc.index_version 的最小值是 1）")
    void zeroIndexVersionIsRejected() throws Exception {
        TestHttp.Resp resp = ingest(docBody(DOC_PENDING_V1, "PARSING", 0));

        assertThat(resp.status()).isEqualTo(400);
        assertThat(ingestCode(resp)).isEqualTo(10001);
    }

    // =====================================================================
    // 五、#37 检索日志落库
    // =====================================================================

    @Test
    @DisplayName("检索日志：整行字段都落对（含 question 去首尾空白、segmentIds 序列化成 JSON）")
    void retrievalLogIsPersisted() throws Exception {
        Map<String, Object> body = logBody("trace-persist-001");
        body.put("sessionId", "9001");
        body.put("messageId", "9002");
        body.put("question", "  年假有几天  ");
        body.put("hit", true);
        body.put("rejected", false);
        body.put("topScore", 0.87654);
        body.put("segmentIds", List.of("9701", "9702"));
        body.put("latencyMs", 321);

        TestHttp.Resp resp = post(RETRIEVAL_LOG, body);

        assertThat(resp.status()).isEqualTo(200);
        assertThat(ingestCode(resp)).isEqualTo(0);
        assertThat(data(resp)).as("文档没定义这个接口的响应体，data 为空").isEmpty();

        Map<String, Object> row = logRow("trace-persist-001");
        assertThat(row.get("session_id")).as("§3.7.2 给的是 string，列是 BIGINT").isEqualTo(9001L);
        assertThat(row.get("message_id")).isEqualTo(9002L);
        assertThat(row.get("question")).isEqualTo("年假有几天");
        assertThat(intOf(row, "hit")).isEqualTo(1);
        assertThat(intOf(row, "rejected")).isEqualTo(0);
        assertThat(String.valueOf(row.get("top_score"))).isEqualTo("0.87654");
        assertThat(row.get("segment_ids")).isEqualTo("[\"9701\",\"9702\"]");
        assertThat(intOf(row, "latency_ms")).isEqualTo(321);
    }

    @Test
    @DisplayName("★ traceId 取值：body 优先于请求头（body 才能区分「一次请求里的两次检索」）")
    void bodyTraceIdWinsOverHeader() throws Exception {
        Map<String, Object> body = logBody("body-trace-aaa");

        post(RETRIEVAL_LOG, body, Map.of("X-Trace-Id", "header-trace-bbb"));

        assertThat(logRow("body-trace-aaa")).isNotEmpty();
        assertThat(traceIdCount("header-trace-bbb")).as("头里的值不该被当成这次检索的 traceId").isZero();
    }

    @Test
    @DisplayName("traceId 回落：body 没带就用请求头里的值（§1.2 与 §3.7.2 的两个来源都要认）")
    void traceIdFallsBackToHeader() throws Exception {
        Map<String, Object> body = logBody(null);

        post(RETRIEVAL_LOG, body, Map.of("X-Trace-Id", "header-trace-ccc"));

        assertThat(logRow("header-trace-ccc")).isNotEmpty();
    }

    @Test
    @DisplayName("两个来源都没有：服务端生成一个 16 位十六进制的 traceId，绝不因为辅助字段丢掉整条日志")
    void missingTraceIdIsGenerated() throws Exception {
        post(RETRIEVAL_LOG, logBody(null));

        String traceId = jdbc.queryForObject(
                "SELECT trace_id FROM ai_retrieval_log WHERE question = ?", String.class, "年假有几天");
        assertThat(traceId).matches("[0-9a-f]{16}");
    }

    @Test
    @DisplayName("body 里的 traceId 不合规（超长）→ 回落到请求头，而不是让 INSERT 报 Data too long")
    void illegalBodyTraceIdIsIgnored() throws Exception {
        Map<String, Object> body = logBody("x".repeat(100));

        post(RETRIEVAL_LOG, body, Map.of("X-Trace-Id", "header-trace-ddd"));

        assertThat(logRow("header-trace-ddd")).isNotEmpty();
        assertThat(traceIdCount("x".repeat(100))).as("超长的值必须被挡在 INSERT 之前").isZero();
    }

    @Test
    @DisplayName("sessionId 不是数字：按 null 落库并继续（不拒收整条日志）")
    void nonNumericSessionIdBecomesNull() throws Exception {
        Map<String, Object> body = logBody("trace-bad-session");
        body.put("sessionId", "not-a-number");

        assertThat(post(RETRIEVAL_LOG, body).status()).isEqualTo(200);

        Map<String, Object> row = logRow("trace-bad-session");
        assertThat(row.get("session_id")).isNull();
        assertThat(row.get("question")).isEqualTo("年假有几天");
    }

    @Test
    @DisplayName("topScore 超出 0~1：按 null 落库（写进 DECIMAL(6,5) 会直接报错）")
    void outOfRangeTopScoreBecomesNull() throws Exception {
        Map<String, Object> body = logBody("trace-bad-score");
        body.put("topScore", 1.5);

        assertThat(post(RETRIEVAL_LOG, body).status()).isEqualTo(200);

        assertThat(logRow("trace-bad-score").get("top_score"))
                .as("钳到 1 会伪造一个「完美命中」，比空着危险")
                .isNull();
    }

    @Test
    @DisplayName("question 超长截断到 2000（列宽就是 2000，不截会 Data too long 丢掉整条）")
    void overlongQuestionIsTruncated() throws Exception {
        Map<String, Object> body = logBody("trace-long-question");
        body.put("question", "问".repeat(2500));

        assertThat(post(RETRIEVAL_LOG, body).status()).isEqualTo(200);

        String stored = jdbc.queryForObject(
                "SELECT question FROM ai_retrieval_log WHERE trace_id = ?", String.class, "trace-long-question");
        assertThat(stored).hasSize(2000);
    }

    @Test
    @DisplayName("segmentIds 为空数组：按 null 落库（[] 与 null 在「有没有命中片段」上是同一件事）")
    void emptySegmentIdsBecomeNull() throws Exception {
        Map<String, Object> body = logBody("trace-empty-segments");
        body.put("segmentIds", List.of());

        assertThat(post(RETRIEVAL_LOG, body).status()).isEqualTo(200);

        assertThat(logRow("trace-empty-segments").get("segment_ids")).isNull();
    }

    @Test
    @DisplayName("latencyMs 为负：10001 + HTTP 400（必填的聚合指标，负值一定是调用方的 bug）")
    void negativeLatencyIsRejected() throws Exception {
        Map<String, Object> body = logBody("trace-bad-latency");
        body.put("latencyMs", -1);

        TestHttp.Resp resp = post(RETRIEVAL_LOG, body);

        assertThat(resp.status()).isEqualTo(400);
        assertThat(ingestCode(resp)).isEqualTo(10001);
        assertThat(traceIdCount("trace-bad-latency")).isZero();
    }

    @Test
    @DisplayName("question / hit / rejected / latencyMs 缺失：10001 + HTTP 400（它们是复盘的主体）")
    void missingRetrievalFieldsAreRejected() throws Exception {
        Map<String, Object> onlyQuestion = new LinkedHashMap<>();
        onlyQuestion.put("question", "年假有几天");

        TestHttp.Resp resp = post(RETRIEVAL_LOG, onlyQuestion);

        assertThat(resp.status()).isEqualTo(400);
        assertThat(ingestCode(resp)).isEqualTo(10001);
    }

    // =====================================================================
    // 辅助
    // =====================================================================

    /** ingest 的请求体骨架。{@code chunkCount} / {@code errorMessage} 由用例按需加 */
    private static Map<String, Object> docBody(long docId, String status, int indexVersion) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("docId", String.valueOf(docId));
        body.put("status", status);
        body.put("indexVersion", indexVersion);
        return body;
    }

    /** 检索日志的请求体骨架。{@code traceId} 传 null 表示"这次不带" */
    private static Map<String, Object> logBody(String traceId) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (traceId != null) {
            body.put("traceId", traceId);
        }
        body.put("question", "年假有几天");
        body.put("hit", true);
        body.put("rejected", false);
        body.put("latencyMs", 100);
        return body;
    }

    private TestHttp.Resp ingest(Map<String, Object> body) throws Exception {
        return post(INGEST, body);
    }

    private TestHttp.Resp post(String path, Map<String, Object> body) throws Exception {
        return post(path, body, Map.of());
    }

    /** 带上内部令牌发一次回调。{@code extraHeaders} 只用于给检索日志安排 X-Trace-Id */
    private TestHttp.Resp post(String path, Map<String, Object> body,
                               Map<String, String> extraHeaders) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>(extraHeaders);
        headers.put(InternalTokenFilter.HEADER, TOKEN);
        return http.postJson(path, JSON.writeValueAsString(body), headers);
    }

    /** 解析成响应体根对象。刻意解析而不是搜字符串 —— 后者会把相邻字段的匹配也算成命中 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> root(TestHttp.Resp resp) {
        return JSON.readValue(resp.body(), Map.class);
    }

    private static int ingestCode(TestHttp.Resp resp) {
        return ((Number) root(resp).get("code")).intValue();
    }

    /** 取响应体里的 {@code data}；没有（或不是对象）时返回空 Map */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(TestHttp.Resp resp) {
        Object value = root(resp).get("data");
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    private String docStatus(long docId) {
        return jdbc.queryForObject("SELECT status FROM kb_doc WHERE id = ?", String.class, docId);
    }

    private Integer docIndexVersion(long docId) {
        return jdbc.queryForObject("SELECT index_version FROM kb_doc WHERE id = ?", Integer.class, docId);
    }

    private Integer docChunkCount(long docId) {
        return jdbc.queryForObject("SELECT chunk_count FROM kb_doc WHERE id = ?", Integer.class, docId);
    }

    private String docErrorMessage(long docId) {
        return jdbc.queryForObject("SELECT error_message FROM kb_doc WHERE id = ?", String.class, docId);
    }

    /**
     * 取一行检索日志。
     *
     * <p>键统一转小写：H2 的列标签大小写由连接参数（{@code DATABASE_TO_LOWER}）决定，
     * 不转的话这条断言会随环境变化，而它想断的并不是列名大小写。
     */
    private Map<String, Object> logRow(String traceId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT trace_id, session_id, message_id, question, hit, rejected, "
                        + "top_score, segment_ids, latency_ms FROM ai_retrieval_log WHERE trace_id = ?",
                traceId);
        assertThat(rows).as("traceId=%s 的检索日志应当恰好有一行", traceId).hasSize(1);

        Map<String, Object> lower = new LinkedHashMap<>();
        rows.get(0).forEach((key, value) -> lower.put(key.toLowerCase(Locale.ROOT), value));
        return lower;
    }

    private int traceIdCount(String traceId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_retrieval_log WHERE trace_id = ?", Integer.class, traceId);
        return count == null ? 0 : count;
    }

    /** TINYINT/INT 列在不同驱动下可能是 Byte/Short/Integer，统一按 Number 取整 */
    private static int intOf(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).intValue();
    }
}
