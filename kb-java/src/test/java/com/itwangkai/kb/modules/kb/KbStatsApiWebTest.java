package com.itwangkai.kb.modules.kb;

import com.itwangkai.kb.security.TestHttp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /api/kb/stats} 统计看板（§3.3.6）的真容器 + 真 HTTP 测试
 * （{@code RANDOM_PORT}，夹具见 {@code sql/reset-kb-stats.sql}）。
 *
 * <p><b>为什么不是 MockMvc</b>：这里要断言的是「安全层的过滤器链 + 路由匹配（
 * {@code /stats} 不能被 {@code /{id}} 抢走）+ 权限范围判定 + 四组手写聚合 SQL
 * （半开时间窗口、逻辑删除、NULL 语义、按天分组、nearest-rank 取位）」叠在一起的结果。
 * 其中"路由匹配"和"权限范围"这两条恰恰是 MockMvc 给不出可信答案的。
 *
 * <p><b>为什么这个类会注入 {@code ObjectMapper}</b>（本项目其它测试刻意不注入）：
 * 现有的 {@code value()} / {@code itemOf()} 那套正则断言是为**扁平**的列表响应写的。
 * 统计响应里有两层数组（{@code trend[]} 每天 4 个字段、{@code topQueries[]} 每项 3 个），
 * 用正则去数"第 3 天的 hitRate"要写出一堆带下标的模式，而且模式本身成了被测对象 ——
 * 断言写错的概率比实现写错的概率还高。这里老老实实解析成树。
 *
 * <p><b>每个方法前后各跑一次 SQL</b>：前面是重摆夹具（外加 {@code reset-kb-grant.sql}），
 * 后面是打扫干净。为什么非要打扫见 {@code cleanup-kb-stats.sql} 的文件头。
 *
 * <p><b>★ 为什么要顺带重置 {@code kb_grant}（这是全量跑才暴露出来的一个坑）</b>：
 * 本类的"可见范围"完全由授权表决定（zhangsan 能看到 9001/9002/9004 就是靠那条
 * 种子授权 9501），而 {@code KbGrantWebTest} 里有一条用例是"授权后立刻生效：
 * zhangsan 从此能读 9003" —— 它自己每个方法前会重置，但<b>最后一个方法留下的那行没人清</b>。
 * 于是单独跑本类是绿的、全量跑就是红的：9003 进了 zhangsan 的可见范围，
 * 覆盖率从 0.75 变成 0.8（多算了 9003 下那篇就绪文档）、topQueries 里冒出一条
 * "不该被别人看到的问题"、平均值也跟着偏。
 *
 * <p>治法不是去改 {@code KbGrantWebTest} 的断言，也不是把自己的期望值改成"随环境浮动" ——
 * 而是<b>本类自己声明前置条件</b>。测试依赖共享内存库时，"我假设现在是种子状态"这件事
 * 必须由自己保证，不能靠"应该不会有别人改过"。这里直接复用 KbGrantWebTest 那个
 * {@code reset-kb-grant.sql}（一份种子定义、两处使用），而不是再抄一遍 INSERT。
 *
 * <p><b>为什么不用"运行时用 SQL 算期望值"绕开</b>：那样确实能让用例在任何脏环境下都绿，
 * 但代价是**断言不再是规格** —— 一旦范围判定错了，用同样错的口径算出来的期望值
 * 会和错误结果一起对上，测试变成"实现的自拍照"。夹具类断言的期望值必须写死，
 * 脏环境则要显式清洗。
 *
 * <p><b>这里证不了的事</b>：V4 迁移本身 —— {@code schema-kbdemo.sql} 是按<b>最终形态</b>
 * 直接建表的，H2 不走 Flyway、也不支持 MySQL 的 {@code KEY name (col)} 语法。
 * "真库上那一列真的加上了、索引真的建了、旧行真的是 NULL、{@code kb_id IN (...)} 真的
 * 走的是 idx_kb_created"由 {@code tools/verify/kb_stats.py} 在真实 MySQL 上验。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Sql(scripts = {"classpath:sql/reset-kb-grant.sql", "classpath:sql/reset-kb-stats.sql"},
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@Sql(scripts = "classpath:sql/cleanup-kb-stats.sql",
        executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
@DisplayName("/api/kb/stats：范围判定、时间窗口、比率与 P95、Top20")
class KbStatsApiWebTest {

    private static final String PASSWORD = "admin123456";

    /** 夹具知识库（见 schema-kbdemo.sql 的种子） */
    private static final long KB_STAFF_POLICY = 9001L;   // INTERNAL，owner lisi
    private static final long KB_RD_INTERNAL = 9002L;    // PRIVATE，owner zhangsan
    private static final long KB_HR_PRIVATE = 9003L;     // PRIVATE，owner lisi，无授权
    private static final long KB_DEPT_SHARED = 9004L;    // PRIVATE，授给部门 1000 含子部门
    private static final long KB_ABSENT = 9999L;         // 库里不存在

    /** 固定窗口的参数串（夹具日志都在 2026-02，所以断言可以写死） */
    private static final String WINDOW_PARAMS = "from=2026-02-01&to=2026-02-07";
    private static final String WINDOW = "?" + WINDOW_PARAMS;
    /** 指定 9002 + 固定窗口：用得最多，单独一个常量，免得每处都要写一遍 {@code &} */
    private static final String QUERY_9002 = "?kbId=" + KB_RD_INTERNAL + "&" + WINDOW_PARAMS;

    private static final Timestamp WINDOW_START = Timestamp.valueOf("2026-02-01 00:00:00");
    private static final Timestamp WINDOW_END = Timestamp.valueOf("2026-02-08 00:00:00");

    /** 只有 9955 那一条落在里面，专门用来验时间条件 */
    private static final String JAN_WINDOW = "?kbId=" + KB_RD_INTERNAL + "&from=2026-01-01&to=2026-01-31";

    /** 夹具里"不该被 zhangsan 看到"的两类日志：别人的库、没有归属 */
    private static final String QUESTION_OTHERS_KB = "不该被别人看到的问题";
    private static final String QUESTION_NO_KB = "没有归属的日志";

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    private TestHttp http;
    private String zhangsan;
    private String lisi;

    @BeforeEach
    void setUp() throws Exception {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        zhangsan = login("zhangsan");
        lisi = login("lisi");
    }

    // ==================================================================
    // 一、路由与认证
    // ==================================================================

    @Test
    @DisplayName("未登录访问统计 → 401 / 10002（安全层先于 MVC）")
    void anonymousIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/stats");
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("★ /api/kb/stats 必须命中统计方法，不能被 /api/kb/{id} 抢走")
    void statsRouteIsNotShadowedByDetailRoute() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/stats", zhangsan);

        // 被 {id} 抢走的话，id="stats" 会走到详情接口、由 IdUtils 抛 10001。
        // 断 10001 的"不是"比只断 200 更能说明问题 —— 200 也可能来自别的分支。
        assertThat(r.body()).as("路由被 /{id} 抢走了？").doesNotContain("\"code\":10001");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");
        assertThat(r.body()).contains("\"docCoverage\"");
    }

    @Test
    @DisplayName("加了 /stats 之后，/api/kb/{id} 详情仍然照常工作")
    void detailRouteStillWorks() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_RD_INTERNAL, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("研发内部库");
    }

    // ==================================================================
    // 二、参数校验
    // ==================================================================

    @Test
    @DisplayName("参数非法一律 400 / 10001：kbId 不是数字、日期格式错、from > to、范围过长")
    void badParamsAreRejected() throws Exception {
        assertCode(http.get("/api/kb/stats?kbId=abc", zhangsan), 400, 10001);
        assertCode(http.get("/api/kb/stats?from=2026-2-1", zhangsan), 400, 10001);
        assertCode(http.get("/api/kb/stats?from=2026-13-45&to=2026-02-07", zhangsan), 400, 10001);
        assertCode(http.get("/api/kb/stats?from=2026-02-07&to=2026-02-01", zhangsan), 400, 10001);
        assertCode(http.get("/api/kb/stats?from=2020-01-01&to=2021-01-01", zhangsan), 400, 10001);
    }

    @Test
    @DisplayName("kbId 无权限 → 403 / 10003；kbId 不存在 → 也是 403 / 10003（不给探测 ID 的路）")
    void kbIdWithoutPermissionIsForbidden() throws Exception {
        // 9003 是 lisi 的私有库，zhangsan 没份
        assertCode(http.get("/api/kb/stats?kbId=" + KB_HR_PRIVATE, zhangsan), 403, 10003);
        // 不存在的 ID 与"存在但无权"给同一个码，两者无法区分
        assertCode(http.get("/api/kb/stats?kbId=" + KB_ABSENT, zhangsan), 403, 10003);
    }

    // ==================================================================
    // 三、单库统计（把七个字段逐个对一遍）
    // ==================================================================

    @Test
    @DisplayName("★ kbId=9002：三个比率、平均与 P95 都对上，且分母是 SQL 数出来的那个数")
    void singleKbStats() throws Exception {
        JsonNode data = data("/api/kb/stats" + QUERY_9002, zhangsan);

        // 先对夹具本身做一次 SQL 对账：期望值算错时，失败信息里能直接看出是夹具漂了
        long docCount = count("SELECT COUNT(*) FROM kb_doc WHERE kb_id = ? AND deleted = 0", KB_RD_INTERNAL);
        long readyCount = count("SELECT COUNT(*) FROM kb_doc WHERE kb_id = ? AND deleted = 0 AND status = 'READY'",
                KB_RD_INTERNAL);
        long logCount = count("SELECT COUNT(*) FROM ai_retrieval_log WHERE kb_id = ? AND created_at >= ? AND created_at < ?",
                KB_RD_INTERNAL, WINDOW_START, WINDOW_END);
        assertThat(docCount).as("9002 的未删文档：9601 READY + 9602 PENDING + 夹具 9931；9932 已逻辑删除").isEqualTo(3);
        assertThat(readyCount).as("其中 READY 的是 9601 与 9931").isEqualTo(2);
        assertThat(logCount).as("9002 在窗口内的日志（9955 在 1 月，不算）").isEqualTo(10);

        assertThat(data.get("docCoverage").asDouble()).as("2 / 3").isEqualTo(0.6667);
        assertThat(data.get("hitRate").asDouble()).as("命中 7 / 总 10").isEqualTo(0.7);
        assertThat(data.get("rejectRate").asDouble()).as("拒答 2 / 总 10").isEqualTo(0.2);
        assertThat(data.get("avgLatencyMs").asInt())
                .as("十次延迟合计 33600 / 10")
                .isEqualTo(3360);
        assertThat(data.get("p95LatencyMs").asInt()).as("10 条里 ceil(0.95×10)=10，取第 10 个 = 最大 = 8000")
                .isEqualTo(8000);
    }

    @Test
    @DisplayName("★ 已逻辑删除的文档不进覆盖率分母（漏了它会从 2/3 变成 2/4）")
    void deletedDocIsExcludedFromCoverage() throws Exception {
        JsonNode data = data("/api/kb/stats" + QUERY_9002, zhangsan);

        // 夹具 9932 是同一库下 deleted = 1 的 READY 文档。它若被算进去，
        // 分母会 +1、分子也 +1 → 覆盖率从 0.6667 变成 0.5。
        assertThat(data.get("docCoverage").asDouble()).isEqualTo(0.6667);
        assertThat(count("SELECT COUNT(*) FROM kb_doc WHERE kb_id = ? AND deleted = 1", KB_RD_INTERNAL))
                .as("夹具确实造了已删文档，否则这条断言什么都没验").isEqualTo(1);
    }

    @Test
    @DisplayName("PENDING 文档算进分母（覆盖率衡量的是'处理得怎么样'，不是'有多少篇就绪'）")
    void pendingDocCountsInDenominator() throws Exception {
        // 9002 的 3 篇里只有 2 篇 READY：9602 是 PENDING。
        // 若哪天有人把分母改成"只算终态"，这个数会变成 1.0，这里立刻变红。
        JsonNode data = data("/api/kb/stats" + QUERY_9002, zhangsan);
        assertThat(data.get("docCoverage").asDouble()).isEqualTo(0.6667);
    }

    // ==================================================================
    // 四、全部可见库（并集范围与权限隔离）
    // ==================================================================

    @Test
    @DisplayName("★ 不传 kbId → 统计全部可见库；别人的私有库与无归属日志都不计")
    void allVisibleKbsAggregate() throws Exception {
        JsonNode data = data("/api/kb/stats" + WINDOW, zhangsan);

        // zhangsan(部门 1001) 的可见范围 = 9001(INTERNAL) + 9002(自己建的) + 9004(授给部门 1000 含子部门)
        // 夹具里对应 10(9002) + 1(9001) + 1(9004) = 12 条；
        // 9003 的那条和 kb_id 为 NULL 的那条都必须**不计**。
        long expected = count("SELECT COUNT(*) FROM ai_retrieval_log "
                + "WHERE kb_id IN (9001, 9002, 9004) AND created_at >= ? AND created_at < ?",
                WINDOW_START, WINDOW_END);
        assertThat(expected).as("SQL 自己算的期望总次数").isEqualTo(12);

        assertThat(data.get("docCoverage").asDouble()).as("(9601 READY + 9931 READY + 9933 READY) / 4 篇").isEqualTo(0.75);
        assertThat(data.get("hitRate").asDouble()).as("命中 8 / 总 12").isEqualTo(0.6667);
        assertThat(data.get("rejectRate").asDouble()).as("拒答 3 / 总 12").isEqualTo(0.25);
        assertThat(data.get("avgLatencyMs").asInt()).as("(33600 + 9000 + 500) / 12 = 3591.67 → 3592").isEqualTo(3592);
        assertThat(data.get("p95LatencyMs").asInt()).as("12 条升序的第 12 个 = 9000").isEqualTo(9000);
    }

    @Test
    @DisplayName("★ 别人库里的检索不计入：9003 那条 latency=1 若漏进来，均值与 P95 都会变")
    void otherUsersKbLogsAreNotCounted() throws Exception {
        JsonNode data = data("/api/kb/stats" + WINDOW, zhangsan);

        assertThat(questions(data)).doesNotContain(QUESTION_OTHERS_KB);
        // 那条的 latency 是 1（夹具里刻意取的），只要它被算进来，平均值与 P95 必然变
        assertThat(data.get("avgLatencyMs").asInt()).isEqualTo(3592);
        assertThat(data.get("p95LatencyMs").asInt()).isEqualTo(9000);

        // 反向对照：lisi 看得到那个库，他查同一个窗口应该只有那一条
        JsonNode lisiData = data("/api/kb/stats?kbId=" + KB_HR_PRIVATE + "&" + WINDOW_PARAMS, lisi);
        assertThat(lisiData.get("docCoverage").asDouble()).as("9003 下只有夹具 9934 一篇，且已就绪").isEqualTo(1.0);
        assertThat(lisiData.get("p95LatencyMs").asInt()).isEqualTo(1);
        assertThat(questions(lisiData)).containsExactly(QUESTION_OTHERS_KB);
        assertThat(lisiData.get("hitRate").asDouble()).isEqualTo(1.0);
        assertThat(lisiData.get("rejectRate").asDouble()).isZero();
    }

    @Test
    @DisplayName("★ kb_id 为 NULL 的日志不计入任何按库统计（V4 的设计取舍，刻意留的洞）")
    void nullKbIdLogsAreNotCounted() throws Exception {
        // 夹具 9954 的 kb_id 是 NULL、latency 是 99999。它若被算进来，
        // 平均值会从 3175 跳到一万上下，P95 会变成 99999 —— 一眼可见。
        assertThat(count("SELECT COUNT(*) FROM ai_retrieval_log WHERE kb_id IS NULL")).as("夹具确实有一条无归属日志")
                .isEqualTo(1);

        JsonNode data = data("/api/kb/stats" + WINDOW, zhangsan);
        assertThat(questions(data)).doesNotContain(QUESTION_NO_KB);
        assertThat(data.get("avgLatencyMs").asInt()).isEqualTo(3592);
        assertThat(data.get("p95LatencyMs").asInt()).isEqualTo(9000);
    }

    // ==================================================================
    // 五、时间窗口
    // ==================================================================

    @Test
    @DisplayName("★ 不传 from/to → 近 7 天；夹具都在 2026-02/01，所以七个点全为 0")
    void defaultWindowIsLastSevenDays() throws Exception {
        JsonNode data = data("/api/kb/stats", zhangsan);

        LocalDate today = LocalDate.now();
        JsonNode trend = data.get("trend");
        assertThat(trend.size()).as("默认 7 天，含今天").isEqualTo(7);
        assertThat(trend.get(6).get("date").asText())
                .isEqualTo(today.format(DateTimeFormatter.ISO_LOCAL_DATE));
        assertThat(trend.get(0).get("date").asText())
                .isEqualTo(today.minusDays(6).format(DateTimeFormatter.ISO_LOCAL_DATE));

        // 全 0 不是"没数据" —— 是一条实打实的断言：时间条件真的生效了。
        // 谁把 WHERE 里的时间范围删掉，这里立刻会看到 12、2860、3175 这些数。
        for (int i = 0; i < trend.size(); i++) {
            assertThat(trend.get(i).get("requestCount").asLong()).as("trend[" + i + "]").isZero();
        }
        assertThat(data.get("hitRate").asDouble()).isZero();
        assertThat(data.get("rejectRate").asDouble()).isZero();
        assertThat(data.get("avgLatencyMs").asInt()).isZero();
        assertThat(data.get("p95LatencyMs").asInt()).isZero();
        assertThat(data.get("topQueries").size()).isZero();

        // 覆盖率与检索量无关，它**不看时间窗口** —— 默认窗口下照样是 0.75 而不是 0
        assertThat(data.get("docCoverage").asDouble()).isEqualTo(0.75);
    }

    @Test
    @DisplayName("窗口是半开区间 [from, to+1天)：1 月窗口只含 9955 那一条")
    void windowIsHalfOpen() throws Exception {
        JsonNode data = data("/api/kb/stats" + JAN_WINDOW, zhangsan);

        assertThat(data.get("hitRate").asDouble()).isEqualTo(1.0);
        assertThat(data.get("rejectRate").asDouble()).isZero();
        assertThat(data.get("avgLatencyMs").asInt()).isEqualTo(88888);
        assertThat(data.get("p95LatencyMs").asInt()).as("只有 1 条时 P95 就是它").isEqualTo(88888);
        assertThat(questions(data)).containsExactly("窗口外的问题");

        JsonNode trend = data.get("trend");
        assertThat(trend.size()).as("1 月 1 日到 31 日，一天一个点").isEqualTo(31);
        assertThat(trend.get(0).get("date").asText()).isEqualTo("2026-01-01");
        assertThat(trend.get(30).get("date").asText()).isEqualTo("2026-01-31");
        assertThat(trend.get(14).get("date").asText()).isEqualTo("2026-01-15");
        assertThat(trend.get(14).get("requestCount").asLong()).isEqualTo(1);
        assertThat(trend.get(13).get("requestCount").asLong()).as("1 月 14 日没有日志").isZero();
        assertThat(trend.get(15).get("requestCount").asLong()).isZero();
    }

    @Test
    @DisplayName("★ trend 补零：范围内没请求的那天是 0 值点，不是缺一格")
    void trendIsZeroFilled() throws Exception {
        JsonNode data = data("/api/kb/stats" + QUERY_9002, zhangsan);

        assertThat(digest(data)).containsExactly(
                "2026-02-01/2/1.0/0.0",
                "2026-02-02/1/1.0/0.0",
                "2026-02-03/2/0.5/0.5",
                "2026-02-04/0/0.0/0.0",
                "2026-02-05/3/0.6667/0.3333",
                "2026-02-06/2/0.5/0.0",
                "2026-02-07/0/0.0/0.0");
    }

    // ==================================================================
    // 六、topQueries
    // ==================================================================

    @Test
    @DisplayName("★ topQueries：按次数降序，同频次按问题文本升序；hit 表示'从没命中过'")
    void topQueriesShape() throws Exception {
        JsonNode data = data("/api/kb/stats" + QUERY_9002, zhangsan);
        JsonNode top = data.get("topQueries");

        assertThat(top.size()).isEqualTo(5);
        // 第一名频次唯一（3），不依赖中英文的排序规则差异
        assertThat(top.get(0).get("question").asText()).isEqualTo("年假有几天");
        assertThat(top.get(0).get("count").asLong()).isEqualTo(3);
        assertThat(top.get(0).get("hit").asBoolean()).as("三次全部命中").isTrue();

        // 同频次（都是 2）的两条 ASCII 问题：两边数据库都认 a < b，所以顺序是稳的。
        // 中文那两条只断言内容，不断言相对名次 —— 理由见 reset-kb-stats.sql 的说明。
        assertThat(indexOfQuestion(top, "alpha question")).isLessThan(indexOfQuestion(top, "beta question"));

        Map<String, String> counts = new LinkedHashMap<>();
        for (int i = 0; i < top.size(); i++) {
            JsonNode item = top.get(i);
            counts.put(item.get("question").asText(),
                    item.get("count").asLong() + "/" + (item.get("hit").asBoolean() ? "hit" : "miss"));
        }
        assertThat(counts).containsEntry("年假有几天", "3/hit")
                .containsEntry("报销流程", "2/hit")
                .containsEntry("alpha question", "2/hit")
                .containsEntry("beta question", "2/hit")
                .containsEntry("年假有几天？", "1/miss");
    }

    @Test
    @DisplayName("★ '年假有几天' 与 '年假有几天？' 是两个问题（未归一化，待定项 ⑤ 的现状）")
    void questionIsNotNormalizedYet() throws Exception {
        JsonNode data = data("/api/kb/stats" + QUERY_9002, zhangsan);
        List<String> questions = questions(data);

        // 这不是 bug，是"归一化在哪一侧做、规则是什么"还没跟 Python 敲定的直接后果。
        // 把它钉成**已知行为**：哪天定了归一化口径，这条会红，正好提醒去改 topQueries 的对账口径。
        assertThat(questions).contains("年假有几天").contains("年假有几天？");
        assertThat(questions.indexOf("年假有几天")).isNotEqualTo(questions.indexOf("年假有几天？"));
    }

    @Test
    @DisplayName("★ Top 20 上限：25 个同频次问题只回 20 个，且是同频次里文本最小的那 20 个")
    void topQueriesIsLimitedToTwenty() throws Exception {
        // 用同频次（都是 1）的 ASCII 问题，让"取哪 20 个"由第二排序键唯一确定 ——
        // 这样断言既能验 LIMIT，又顺带验了 `question ASC` 这个兜底排序键。
        for (int i = 1; i <= 25; i++) {
            insertLog(9960 + i, KB_RD_INTERNAL, String.format("q%02d", i), 5, "2025-04-01 10:00:00");
        }

        JsonNode data = data("/api/kb/stats?kbId=" + KB_RD_INTERNAL + "&from=2025-04-01&to=2025-04-02", zhangsan);
        JsonNode top = data.get("topQueries");

        assertThat(top.size()).isEqualTo(20);
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            expected.add(String.format("q%02d", i));
        }
        assertThat(questions(data)).containsExactlyElementsOf(expected);
    }

    // ==================================================================
    // 七、P95 的取位（用自造样本把名次钉死）
    // ==================================================================

    @Test
    @DisplayName("★ P95 是 nearest-rank：20 条延迟 1..20 → 取第 19 个（19），不是最大也不是插值")
    void p95IsNearestRank() throws Exception {
        // 延迟 1..20，平均 10.5 → 四舍五入 11；0.95 × 20 = 19 → 升序第 19 个 = 19。
        // 用"取最大值"或"插值"的实现分别会得到 20 和 19.05，两者都与 19 不同。
        for (int i = 1; i <= 20; i++) {
            insertLatencyLog(9955 + i, KB_RD_INTERNAL, i, "2025-03-01 10:00:00");
        }

        JsonNode data = data("/api/kb/stats?kbId=" + KB_RD_INTERNAL + "&from=2025-03-01&to=2025-03-02", zhangsan);

        assertThat(data.get("avgLatencyMs").asInt()).as("10.5 四舍五入").isEqualTo(11);
        assertThat(data.get("p95LatencyMs").asInt()).isEqualTo(19);
        assertThat(data.get("hitRate").asDouble()).as("20 条全是 hit=1").isEqualTo(1.0);
    }

    // ==================================================================
    // 八、与 #37 回调的对接（V4 那一列是这条链的另一半）
    // ==================================================================

    @Test
    @DisplayName("★ #37 上报带 kbId → 落进 V4 新列，同一个库的统计立刻查得到")
    void callbackReportedKbIdLandsInStats() throws Exception {
        String internalToken = environment.getRequiredProperty("kb.internal.token");
        String body = "{\"kbId\":\"9002\",\"question\":\"回调上报的问题\","
                + "\"hit\":true,\"rejected\":false,\"latencyMs\":123}";

        // 没有共享密钥的请求一律进不来（本测试顺带确认这条链的闸门还在）
        assertCode(http.postJson("/internal/ai/callback/retrieval-log", body, Map.of()), 401, 10002);

        TestHttp.Resp ok = http.postJson("/internal/ai/callback/retrieval-log", body,
                Map.of("X-Internal-Token", internalToken));
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(count("SELECT COUNT(*) FROM ai_retrieval_log"
                + " WHERE kb_id = 9002 AND question = '回调上报的问题'"))
                .as("kbId 必须真的写进 V4 那一列，而不是被容忍性降级吃成 NULL")
                .isEqualTo(1);

        // 用默认窗口查（回调写的是"现在"的时间，不在固定窗口里）
        JsonNode data = data("/api/kb/stats?kbId=" + KB_RD_INTERNAL, zhangsan);
        assertThat(questions(data)).containsExactly("回调上报的问题");
        assertThat(data.get("hitRate").asDouble()).isEqualTo(1.0);
        assertThat(data.get("avgLatencyMs").asInt()).isEqualTo(123);
        assertThat(data.get("p95LatencyMs").asInt()).isEqualTo(123);
    }

    @Test
    @DisplayName("kbId 不是数字时照收不拒，落 NULL（一条日志不该因为辅助字段整条丢掉）")
    void nonNumericKbIdIsTolerratedButNotStored() throws Exception {
        String internalToken = environment.getRequiredProperty("kb.internal.token");
        String body = "{\"kbId\":\"abc\",\"question\":\"坏 kbId\","
                + "\"hit\":false,\"rejected\":true,\"latencyMs\":1}";

        TestHttp.Resp ok = http.postJson("/internal/ai/callback/retrieval-log", body,
                Map.of("X-Internal-Token", internalToken));

        assertThat(ok.status()).as("不能因为辅助字段非法就整条拒收").isEqualTo(200);
        assertThat(count("SELECT COUNT(*) FROM ai_retrieval_log"
                + " WHERE question = '坏 kbId' AND kb_id IS NULL"))
                .as("落 NULL，随后被按库统计自然地排除掉")
                .isEqualTo(1);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private JsonNode data(String path, String token) throws Exception {
        TestHttp.Resp r = http.get(path, token);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        JsonNode root = objectMapper.readTree(r.body());
        assertThat(root.get("code").asInt()).as(r.body()).isZero();
        return root.get("data");
    }

    private static void assertCode(TestHttp.Resp r, int status, int code) {
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        assertThat(r.body()).as(r.body()).contains("\"code\":" + code);
    }

    /** {@code question} 去重后的列表（按响应顺序） */
    private static List<String> questions(JsonNode data) {
        List<String> out = new ArrayList<>();
        JsonNode top = data.get("topQueries");
        for (int i = 0; i < top.size(); i++) {
            out.add(top.get(i).get("question").asText());
        }
        return out;
    }

    private static int indexOfQuestion(JsonNode top, String question) {
        for (int i = 0; i < top.size(); i++) {
            if (question.equals(top.get(i).get("question").asText())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 把 trend 拍成 {@code "日期/次数/命中率/拒答率"} 的字符串列表。
     *
     * <p>直接比字符串而不是逐字段比：失败信息会一次打出全部 7 天，
     * 比"第 3 天期望 0.5 实际 0.6667"这种只报一处的形式好定位得多。
     */
    private static List<String> digest(JsonNode data) {
        List<String> out = new ArrayList<>();
        JsonNode trend = data.get("trend");
        for (int i = 0; i < trend.size(); i++) {
            JsonNode p = trend.get(i);
            out.add(p.get("date").asText() + "/" + p.get("requestCount").asLong()
                    + "/" + p.get("hitRate").asDouble() + "/" + p.get("rejectRate").asDouble());
        }
        return out;
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    /** 插一条"有召回、没拒答"的日志，问题文本自己给 */
    private void insertLog(long id, long kbId, String question, int latencyMs, String createdAt) {
        jdbc.update("INSERT INTO ai_retrieval_log"
                        + " (id, trace_id, kb_id, question, hit, rejected, latency_ms, created_at)"
                        + " VALUES (?,?,?,?,1,0,?,?)",
                id, "stats-" + id, kbId, question, latencyMs, Timestamp.valueOf(createdAt));
    }

    /** 插一条延迟为 {@code latency} 的日志，问题文本由延迟决定（保证不重名） */
    private void insertLatencyLog(long id, long kbId, int latency, String createdAt) {
        insertLog(id, kbId, "latency-" + latency, latency, createdAt);
    }

    private String login(String username) throws Exception {
        TestHttp.Resp r = http.postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(r.status()).as("登录失败 " + username + "：" + r.body()).isEqualTo(200);
        return objectMapper.readTree(r.body()).get("data").get("token").asText();
    }
}
