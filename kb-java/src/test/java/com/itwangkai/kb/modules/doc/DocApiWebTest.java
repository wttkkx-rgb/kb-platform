package com.itwangkai.kb.modules.doc;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /api/doc} 五个接口（§3.5.5 ~ §3.5.9）的真容器 + 真 HTTP 测试（{@code RANDOM_PORT}）。
 *
 * <p><b>为什么不是 MockMvc</b>：这里要断言的是「安全层的过滤器链 + Bean Validation +
 * 按库判权限 + 手写 SQL 的 {@code IN (...)} / 排序 / 条件更新 + ETag 协商 + H2 里真实落库的那一行」
 * 叠在一起的结果。MockMvc 绕过过滤器链，"未登录 401""绕过按钮直打接口仍 403"这两类断言
 * 会给出虚假的安心感。
 *
 * <p><b>靶子数据</b>挂在真实存在的 9002 / 9004 / 9003 上（为什么不挂悬空 kb_id，
 * 见 {@code sql/reset-doc-api.sql} 的文件头），每个方法前由 {@code @Sql} 重摆一遍。
 *
 * <p><b>这里证不了的两件事</b>（别把绿色当成"全对"）：
 * <ol>
 *   <li>{@code ON UPDATE CURRENT_TIMESTAMP} —— H2 对它的支持和 MySQL 不一致，
 *       "改了状态之后 {@code updated_at} 是否前移"只能由真库脚本验。</li>
 *   <li>{@code reindex} 里"条件更新落空 → 30003"那条分支 —— 它只在
 *       "读出来"与"写回去"之间状态被改走时才成立，HTTP 测试没法插进那个窗口。
 *       它由 {@code DocServiceImplUnitTest} 用桩补上（同包的另一个类）。</li>
 * </ol>
 *
 * <p><b>另外六个接口没有用例是有意的</b>：§3.5.1~3.5.4（上传）与 §3.5.10（下载）
 * 需要对象存储、§3.5.11 需要 Python，都没有实现（见 {@code DocController} 的类注释）。
 * 不为覆盖率给不存在的东西补空壳断言。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Sql(scripts = "classpath:sql/reset-doc-api.sql",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@DisplayName("/api/doc：权限过滤、排序、ETag 协商、删除与重建")
class DocApiWebTest {

    private static final String PASSWORD = "admin123456";

    /** 种子知识库，见 schema-kbdemo.sql。9002 的 owner 是 zhangsan */
    private static final long KB_RD = 9002L;
    /** lisi 的私有库：zhangsan 对它一行都看不见 */
    private static final long KB_HR = 9003L;
    /** 授给 DEPT 1000（含子部门）READ 的库：zhangsan 能读、不能写 */
    private static final long KB_DEPT = 9004L;

    /** 本类夹具的标题前缀 —— 只按它过滤，就能把种子文档 9601/9602 完全排除在外 */
    private static final String PREFIX = "DOCAPI";

    private static final long DOC_FULL = 9820L;    // READY，详情靶子（可选字段全给）
    private static final long DOC_MD = 9821L;      // READY，created 最早、size 最小、updated 居中
    private static final long DOC_DOCX = 9822L;    // READY，created 居中、size 居中、updated 最早
    private static final long DOC_FAILED = 9823L;  // FAILED，终态，可删可重建
    private static final long DOC_PENDING = 9824L; // PENDING，非终态，删/重建都要被拦
    private static final long DOC_READONLY = 9825L;// 挂在 9004：可读不可写
    private static final long DOC_HIDDEN = 9826L;  // 挂在 9003：对 zhangsan 不可见
    private static final long DOC_ABSENT = 9899L;  // 库里不存在的 ID

    /** "研发规范" 的 URL 编码。测试的 URI 里不塞非 ASCII，免得某个 HTTP 客户端实现改了口径 */
    private static final String ZH_TITLE = "%E7%A0%94%E5%8F%91%E8%A7%84%E8%8C%83";

    /**
     * kb-ai 的桩。<b>2026-10-19 起 {@code reindex} 会真的投递 {@code /ai/ingest}</b>
     * （V6 给 {@code kb_doc} 补了 {@code dept_id}，投递需要的数据才齐），
     * 不架桩的话每条重建用例都会以 {@code 50002} 结束 —— 而且失败原因看起来像"重建接口坏了"。
     */
    private static final StubHttpServer STUB = startStub();

    private static StubHttpServer startStub() {
        try {
            return StubHttpServer.start(DocApiWebTest::respond);
        } catch (IOException e) {
            throw new IllegalStateException("kb-ai 桩起不来", e);
        }
    }

    /**
     * 桩的应答，按路径分派。
     *
     * <p>{@code /ai/segment/{id}} 的 id 形态是 {@code {docId}-{indexVersion}-{chunkIndex}}，
     * 所以桩能从路径里自己解析出 docId —— 这样"Java 转发对了没有"就能用真接口验，
     * 而不必把整条链路 mock 掉。
     *
     * <p>版本号是 {@code 99} 的一律回 404：那是"重建索引之后旧引用失效"的模拟，
     * 用来验 Java 把 404 翻译成 {@code 10004} 而不是 {@code 40002}。
     */
    private static StubHttpServer.Answer respond(StubHttpServer.Request request) {
        String path = request.path() == null ? "" : request.path();
        if (path.startsWith("/ai/segment/")) {
            String segmentId = path.substring("/ai/segment/".length());
            String[] parts = segmentId.split("-");
            if (parts.length >= 2 && "99".equals(parts[1])) {
                return StubHttpServer.Answer.status(404);
            }
            String docId = parts.length > 0 ? parts[0] : "";
            return StubHttpServer.Answer.json(
                    "{\"segmentId\":\"" + segmentId + "\",\"docId\":\"" + docId + "\","
                            + "\"docTitle\":\"DOCAPI-合同模板\","
                            + "\"content\":\"第 3.2 节：年假按工龄计算。\","
                            + "\"headingPath\":\"员工手册 > 第三章 考勤 > 3.2 年假\","
                            + "\"pageNo\":18}");
        }
        return StubHttpServer.Answer.json("{\"accepted\":true,\"taskId\":\"task-docapi-1\"}");
    }

    /** 把出站地址指到桩上。kbdemo profile 里默认是 {@code 127.0.0.1:18000}（没人监听）。 */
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
        seedStorageFiles();
    }

    /**
     * 给种子文档放一份真实的字节。
     *
     * <p><b>为什么非放不可</b>：{@code reindex} 现在真的会投递 {@code /ai/ingest}，
     * 而投递前要调 {@code StorageService#fetchableUrl} 把 {@code oss_key} 变成下游能读的地址 ——
     * 那个方法<b>会先确认文件在</b>（{"不确定的东西不要发出去"}，见
     * {@code LocalDiskStorage#fetchableUrl} 的注释）。文件不存在就抛，整条重建变成 50002，
     * 而失败原因看起来像"重建接口坏了"。
     *
     * <p>每次用例都重写一遍：{@code DocUploadApiWebTest} 会清 {@code target/test-storage}
     * 这棵树，两个类共用一个目录，谁先跑都不该让另一边的夹具消失。
     */
    private void seedStorageFiles() throws IOException {
        Path root = Path.of("target", "test-storage");
        // 只有会走到 reindex 的两个靶子需要真实字节（9820 READY / 9823 FAILED），
        // 其余种子文档的 oss_key 是 NULL —— 那正好是"历史上传未完成"的真实形态。
        for (String key : List.of("docapi/contract.pdf", "docapi/broken.txt")) {
            Path file = root.resolve(key);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "docapi fixture: " + key);
        }
    }

    /**
     * 用例自己造的数据自己收。
     *
     * <p>H2 是内存库、JVM 退出就没了，但<b>这段必须留着</b>：
     * {@code KbCrudWebTest#detailReturnsStats} 断言 9002 的 {@code docCount == 2}，
     * 而本类往 9002 上挂了 5 行。同一个 JVM 里两个类共用一个 kbdemo 库，
     * 不收就会让它变成 7 —— 而且失败信息只会说"期望 2 实际 7"，完全看不出是谁弄脏的。
     * 清理严格限定在 9820~9829 这一段（见 reset-doc-api.sql）。
     */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM kb_doc WHERE id >= 9820 AND id < 9830");
    }

    // ==================================================================
    // 一、认证与参数层
    // ==================================================================

    @Test
    @DisplayName("未登录访问列表 → 401 / 10002（安全层先于 MVC）")
    void anonymousListIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.get("/api/doc");
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("文档 ID 不是数字 → 400 / 10001")
    void nonNumericDocIdIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/abc", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("pageSize 超过上限 100 → 400 / 10001（Bean Validation 拦下）")
    void oversizedPageSizeIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?pageSize=101", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("sortBy 取值不在白名单 → 400 / 10001，不是静默降级")
    void illegalSortByIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?sortBy=id", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("status 取值认不出 → 400 / 10001")
    void illegalStatusIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?status=WHAT", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    // ==================================================================
    // 二、列表：权限过滤
    // ==================================================================

    @Test
    @DisplayName("列表只含可访问的知识库 —— 看不见 9003 的文档，且不报错")
    void listFiltersByAccessibleKbs() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?pageSize=100", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);

        List<String> ids = docIds(r.body());
        assertThat(ids).as("9002 是 zhangsan 自己的库，9004 授给了 DEPT 1000（含子部门）")
                .contains(String.valueOf(DOC_FULL), String.valueOf(DOC_READONLY));
        assertThat(ids).as("9003 是 lisi 的私有库，一行都不该出现")
                .doesNotContain(String.valueOf(DOC_HIDDEN));
        assertThat(r.body()).as("种子里 9002 上的文档也要在").contains("研发规范 v1");
    }

    @Test
    @DisplayName("同一个库换个人看结果不同 —— 反证过滤是按人算的，不是常量")
    void listDiffersByUser() throws Exception {
        TestHttp.Resp asLisi = http.get("/api/doc?pageSize=100", lisi);
        assertThat(asLisi.status()).as(asLisi.body()).isEqualTo(200);

        List<String> ids = docIds(asLisi.body());
        assertThat(ids).as("9003 是 lisi 自己的库").contains(String.valueOf(DOC_HIDDEN));
        assertThat(ids).as("9002 是 zhangsan 的私有库，lisi 看不见").doesNotContain(String.valueOf(DOC_FULL));
    }

    @Test
    @DisplayName("带无权访问的 kbId 过滤 → 403 / 10003（不是返回空列表）")
    void listWithForbiddenKbIdIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?kbId=" + KB_HR, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
    }

    @Test
    @DisplayName("★ 部门授权（含子部门）带来的可见性止步于 READ —— 能读、不能写")
    void grantedKbIsVisibleButReadOnly() throws Exception {
        TestHttp.Resp list = http.get("/api/doc?kbId=" + KB_DEPT, zhangsan);
        assertThat(list.status()).as("9004 授给了 DEPT 1000 且 include_sub_dept=1，zhangsan 在 1001")
                .isEqualTo(200);
        assertThat(docIds(list.body())).containsExactly(String.valueOf(DOC_READONLY));

        assertThat(http.get("/api/doc/" + DOC_READONLY, zhangsan).status())
                .as("看得见就要能看详情").isEqualTo(200);
        assertThat(http.delete("/api/doc/" + DOC_READONLY, zhangsan).status())
                .as("★ 可见性 ≤ 管理权：这条授权是 READ，不等于 WRITE").isEqualTo(403);
    }

    @Test
    @DisplayName("带 kbId 过滤：只出这个库的行，别的库的靶子一行不出现")
    void listWithKbIdFilter() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?kbId=" + KB_RD + "&keyword=" + PREFIX + "&pageSize=100", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);

        List<String> ids = docIds(r.body());
        assertThat(ids).containsExactlyInAnyOrder(
                String.valueOf(DOC_FULL), String.valueOf(DOC_MD), String.valueOf(DOC_DOCX),
                String.valueOf(DOC_FAILED), String.valueOf(DOC_PENDING));
        assertThat(ids).as("9004 上的那行不属于这个库").doesNotContain(String.valueOf(DOC_READONLY));
    }

    // ==================================================================
    // 三、列表：关键字与状态过滤
    // ==================================================================

    @Test
    @DisplayName("keyword 只匹配 title，不匹配 file_name（§3.5.5 的字段说明）")
    void keywordMatchesTitleOnly() throws Exception {
        TestHttp.Resp byTitle = http.get("/api/doc?kbId=" + KB_RD + "&keyword=" + ZH_TITLE, zhangsan);
        assertThat(byTitle.status()).as(byTitle.body()).isEqualTo(200);
        assertThat(docIds(byTitle.body())).as("9601 的标题是「研发规范 v1」").containsExactly("9601");
        assertThat(totalOf(byTitle.body())).isEqualTo(1L);

        // 9601 的 file_name 是 rd-spec.pdf —— 按文件名搜必须搜不到，
        // 否则"只匹配标题"这条契约就是假的
        TestHttp.Resp byFileName = http.get("/api/doc?kbId=" + KB_RD + "&keyword=rd-spec", zhangsan);
        assertThat(byFileName.status()).as(byFileName.body()).isEqualTo(200);
        assertThat(totalOf(byFileName.body()))
                .as("keyword 一旦被改成也匹配 file_name，这条会变红").isEqualTo(0L);
    }

    @Test
    @DisplayName("status 过滤：FAILED 只出 FAILED 的那一行")
    void statusFilterWorks() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?kbId=" + KB_RD + "&keyword=" + PREFIX + "&status=FAILED", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(docIds(r.body())).containsExactly(String.valueOf(DOC_FAILED));
        assertThat(totalOf(r.body())).isEqualTo(1L);
    }

    @Test
    @DisplayName("status 容忍大小写与首尾空白（跨语言传值常见的笔误）")
    void statusFilterIsCaseInsensitive() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?kbId=" + KB_RD + "&keyword=" + PREFIX + "&status=%20failed%20", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(docIds(r.body())).containsExactly(String.valueOf(DOC_FAILED));
    }

    // ==================================================================
    // 四、列表：三种排序 + 翻页
    // ==================================================================

    @Test
    @DisplayName("sortBy=createdAt&order=asc → 9821 < 9822 < 9820")
    void sortByCreatedAtAscending() throws Exception {
        TestHttp.Resp r = http.get(readableSort("createdAt", "asc"), zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(docIds(r.body())).containsExactly(
                String.valueOf(DOC_MD), String.valueOf(DOC_DOCX), String.valueOf(DOC_FULL));
    }

    @Test
    @DisplayName("sortBy=fileSize&order=desc → 300 > 200 > 100")
    void sortByFileSizeDescending() throws Exception {
        TestHttp.Resp r = http.get(readableSort("fileSize", "desc"), zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(docIds(r.body())).containsExactly(
                String.valueOf(DOC_FULL), String.valueOf(DOC_DOCX), String.valueOf(DOC_MD));
    }

    @Test
    @DisplayName("sortBy=updatedAt&order=asc → 次序与 createdAt 不同，证明排序字段真的换过去了")
    void sortByUpdatedAtAscending() throws Exception {
        TestHttp.Resp r = http.get(readableSort("updatedAt", "asc"), zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        // 夹具里 updated_at 的次序刻意与 created_at 不同（9822 < 9821 < 9820），
        // 否则"排序字段生效"和"降级成了 created_at"两种情况会给出同一个答案
        assertThat(docIds(r.body())).containsExactly(
                String.valueOf(DOC_DOCX), String.valueOf(DOC_MD), String.valueOf(DOC_FULL));
    }

    @Test
    @DisplayName("不给 sortBy → 默认按 createdAt 倒序")
    void defaultSortIsCreatedAtDescending() throws Exception {
        TestHttp.Resp r = http.get("/api/doc?kbId=" + KB_RD + "&keyword=" + PREFIX
                + "&status=READY&pageSize=100", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(docIds(r.body())).containsExactly(
                String.valueOf(DOC_FULL), String.valueOf(DOC_DOCX), String.valueOf(DOC_MD));
    }

    @Test
    @DisplayName("翻页不重不漏：pageSize=2 的三页拼起来正好是全量，且顺序一致")
    void paginationDoesNotSkipOrRepeat() throws Exception {
        List<String> paged = new ArrayList<>();
        for (int page = 1; page <= 3; page++) {
            TestHttp.Resp r = http.get("/api/doc?kbId=" + KB_RD + "&keyword=" + PREFIX
                    + "&sortBy=createdAt&order=asc&pageSize=2&pageNum=" + page, zhangsan);
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            assertThat(totalOf(r.body())).as("每一页都应该报同样的总数 5").isEqualTo(5L);
            paged.addAll(docIds(r.body()));
        }
        assertThat(paged).containsExactly(
                String.valueOf(DOC_MD), String.valueOf(DOC_DOCX), String.valueOf(DOC_FULL),
                String.valueOf(DOC_FAILED), String.valueOf(DOC_PENDING));
    }

    // ==================================================================
    // 五、详情
    // ==================================================================

    @Test
    @DisplayName("详情下发全部字段（19 个参数按位置传，逐个钉住）")
    void detailReturnsEveryField() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);

        assertThat(r.body())
                .contains("\"id\":\"" + DOC_FULL + "\"")
                .contains("\"kbId\":\"" + KB_RD + "\"")
                .contains("\"kbName\":\"研发内部库\"")
                .contains("\"title\":\"" + PREFIX + "-合同模板\"")
                .contains("\"fileName\":\"contract.pdf\"")
                .contains("\"fileType\":\"pdf\"")
                .contains("\"fileSize\":300")
                .contains("\"status\":\"READY\"")
                .contains("\"chunkCount\":5")
                .contains("\"uploadedByName\":\"张三\"")
                // 下面四个**互不相同**的数字是专门防"按位置传参传错序"的：
                // indexVersion=1 / pageCount=12 / headingPathCount=7 三个 int 写反了这里就会红
                .contains("\"indexVersion\":1")
                .contains("\"pageCount\":12")
                .contains("\"ocr\":true")
                .contains("\"headingPathCount\":7")
                // tags 原样是字符串、extraMeta 是 JSON 文本而不是被反序列化后的对象
                .contains("\"tags\":\"a,b\"")
                .contains("\"extraMeta\":\"{");
    }

    @Test
    @DisplayName("★ 详情不下发 ossKey —— 字段本身就不存在于出参里")
    void detailDoesNotCarryOssKey() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body())
                .as("不查回来比'查回来再记得别放出去'安全一个量级")
                .doesNotContain("ossKey").doesNotContain("oss_key").doesNotContain("oss");
    }

    @Test
    @DisplayName("没填的可选字段是 JSON null / false，不是空串")
    void detailOfSparseRowKeepsNulls() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_MD, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body())
                .contains("\"pageCount\":null")
                .contains("\"tags\":null")
                .contains("\"extraMeta\":null")
                .contains("\"ocr\":false")
                .contains("\"headingPathCount\":0")
                .contains("\"indexVersion\":1");
    }

    @Test
    @DisplayName("FAILED 的文档下发 errorMessage")
    void detailCarriesErrorMessageWhenFailed() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FAILED, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"status\":\"FAILED\"")
                .contains("\"errorMessage\":\"解析失败：文件损坏\"");
    }

    @Test
    @DisplayName("不存在的文档 → 404 / 10004（先判存在，再判权限）")
    void detailUnknownIdIsNotFound() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_ABSENT, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    @Test
    @DisplayName("看别人私有库里的文档 → 403 / 10003")
    void detailOnForbiddenKbIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_HIDDEN, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
    }

    // ==================================================================
    // 六、状态 + ETag 协商
    // ==================================================================

    @Test
    @DisplayName("状态 200：带 ETag、progress 取自枚举、finished=true")
    void statusReturnsEtagAndProgress() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.header("ETag")).as("没有 ETag 就没法做条件请求").isNotNull();
        assertThat(r.header("ETag")).startsWith("W/\"").endsWith("\"");
        assertThat(r.header("Cache-Control")).as("no-cache = 每次使用前必须回来校验").isEqualTo("no-cache");
        assertThat(r.body())
                .contains("\"docId\":\"" + DOC_FULL + "\"")
                .contains("\"status\":\"READY\"")
                .contains("\"progress\":100")
                .contains("\"finished\":true");
    }

    @Test
    @DisplayName("非终态：PENDING 的 progress=0 且 finished=false —— 前端据此继续轮询")
    void statusOfPendingIsNotFinished() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_PENDING + "/status", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"status\":\"PENDING\"")
                .contains("\"progress\":0")
                .contains("\"finished\":false");
    }

    @Test
    @DisplayName("条件请求命中 → 304，且响应不带体、ETag 照常回")
    void conditionalRequestReturns304() throws Exception {
        TestHttp.Resp first = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan);
        String etag = first.header("ETag");
        assertThat(etag).isNotNull();

        TestHttp.Resp second = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan,
                Map.of("If-None-Match", etag));
        assertThat(second.status()).as("同样的校验器应该命中 304").isEqualTo(304);
        assertThat(second.body()).as("304 按规范不能带响应体").isEmpty();
        assertThat(second.header("ETag")).as("304 也要回 ETag，否则缓存会失去校验器").isEqualTo(etag);
    }

    @Test
    @DisplayName("If-None-Match: * → 资源存在即 304（RFC 9110，不是匹配字面星号）")
    void wildcardIfNoneMatchReturns304() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan,
                Map.of("If-None-Match", "*"));
        assertThat(r.status()).isEqualTo(304);
        assertThat(r.body()).isEmpty();
    }

    @Test
    @DisplayName("带上不匹配的校验器 → 200（不能无条件 304）")
    void staleEtagFallsBackTo200() throws Exception {
        // 校验器只能放 ASCII：JDK 的 HttpClient 会直接拒绝带非 ASCII 的请求头值
        // （实测报 "IllegalArgument: invalid header value"），中文写在断言消息里就行
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan,
                Map.of("If-None-Match", "W/\"not-this-one-1-0\""));
        assertThat(r.status()).as("校验器对不上就必须给完整响应，否则前端永远看不到新状态")
                .isEqualTo(200);
        assertThat(r.body()).contains("\"status\":\"READY\"");
    }

    @Test
    @DisplayName("★ 只有 indexVersion 变了（READY v1 → READY v2，状态与切片数都没动）→ 旧 ETag 也必须失效")
    void etagChangesWhenOnlyIndexVersionMoves() throws Exception {
        TestHttp.Resp before = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan);
        String oldEtag = before.header("ETag");
        assertThat(before.body()).contains("\"status\":\"READY\"").contains("\"chunkCount\":5");

        // 直接把版本推进一格，status 与 chunk_count 保持原样。
        // 这是 reindex 走完一圈之后的样子（重建 → Python 重新切片 → 又 READY），
        // 也是"ETag 里到底要不要带 indexVersion"唯一能被区分出来的场景：
        // 只比 status+chunkCount 的话，这里会算出一模一样的校验器，于是错返 304，
        // 而前端会拿着**上一版**的状态一直轮询下去。
        jdbc.update("UPDATE kb_doc SET index_version = 2 WHERE id = ?", DOC_FULL);

        TestHttp.Resp after = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan);
        assertThat(after.header("ETag")).as("状态与切片数都没变，只有版本变了 —— 校验器仍必须变")
                .isNotEqualTo(oldEtag);

        TestHttp.Resp conditional = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan,
                Map.of("If-None-Match", oldEtag));
        assertThat(conditional.status())
                .as("★ ETag 里去掉 indexVersion 后，这条会错返 304").isEqualTo(200);
    }

    @Test
    @DisplayName("★ 状态变了之后旧 ETag 不再命中 304")
    void etagChangesAfterReindex() throws Exception {
        TestHttp.Resp before = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan);
        String oldEtag = before.header("ETag");
        assertThat(oldEtag).isNotNull();

        TestHttp.Resp reindexed = http.postJson("/api/doc/" + DOC_FULL + "/reindex", "", zhangsan, Map.of());
        assertThat(reindexed.status()).as(reindexed.body()).isEqualTo(200);

        TestHttp.Resp after = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan);
        assertThat(after.header("ETag")).as("状态与版本都变了，校验器必须跟着变").isNotEqualTo(oldEtag);

        TestHttp.Resp conditional = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan,
                Map.of("If-None-Match", oldEtag));
        assertThat(conditional.status())
                .as("整条链路走下来（重建 → 状态与版本都变），旧校验器必须不再命中")
                .isEqualTo(200);
        assertThat(conditional.body()).contains("\"status\":\"PENDING\"");
    }

    @Test
    @DisplayName("状态接口：不存在 → 404 / 10004；无权 → 403 / 10003")
    void statusRespectsExistenceAndPermission() throws Exception {
        TestHttp.Resp absent = http.get("/api/doc/" + DOC_ABSENT + "/status", zhangsan);
        assertThat(absent.status()).as(absent.body()).isEqualTo(404);
        assertThat(absent.body()).contains("\"code\":10004");

        TestHttp.Resp forbidden = http.get("/api/doc/" + DOC_HIDDEN + "/status", zhangsan);
        assertThat(forbidden.status()).as(forbidden.body()).isEqualTo(403);
        assertThat(forbidden.body()).contains("\"code\":10003");
    }

    // ==================================================================
    // 七、删除
    // ==================================================================

    @Test
    @DisplayName("★ 删除终态文档：逻辑删主表、从列表消失，并真的通知 kb-ai 清切片")
    void deleteTerminalDocRemovesRowAndPurgesAi() throws Exception {
        STUB.clearRequests();

        TestHttp.Resp r = http.delete("/api/doc/" + DOC_FAILED, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");

        assertThat(deletedFlag(DOC_FAILED)).as("主表是逻辑删除：行还在、deleted 变 1").isEqualTo(1);

        // 【这条断言 2026-10-19 换过靶子】原来是"本地切片元数据被物理删掉"，
        // 而那张表整个删掉了 —— 留着那句话会变成一条恒真的断言。
        // 现在切片只剩 kb-ai 那一份，要验的就是"通知真的发出去了、参数对不对"。
        assertThat(STUB.requests()).as("删文档必须调一次 /ai/purge，否则切片永远留在 kb-ai 里")
                .hasSize(1);
        StubHttpServer.Request purge = STUB.lastRequest();
        assertThat(purge.path()).isEqualTo("/ai/purge");
        assertThat(purge.body()).contains("\"kbId\":\"" + KB_RD + "\"")
                .as("docIds 必须是**单元素数组**：空数组在 kb-ai 侧等于「一行都不删」，传错了就是静默无效")
                .contains("\"docIds\":[\"" + DOC_FAILED + "\"]");

        TestHttp.Resp list = http.get("/api/doc?kbId=" + KB_RD + "&keyword=" + PREFIX + "&pageSize=100", zhangsan);
        assertThat(docIds(list.body())).as("删掉的行不该再出现在列表里")
                .doesNotContain(String.valueOf(DOC_FAILED));
        assertThat(totalOf(list.body())).isEqualTo(4L);
    }

    @Test
    @DisplayName("删除非终态文档 → 30003（HTTP 仍是 200），一行都没动")
    void deleteNonTerminalIsRejected() throws Exception {
        TestHttp.Resp r = http.delete("/api/doc/" + DOC_PENDING, zhangsan);
        assertThat(r.status()).as("业务规则冲突走 HTTP 200 + 业务码").isEqualTo(200);
        assertThat(r.body()).contains("\"code\":30003");
        assertThat(deletedFlag(DOC_PENDING)).as("被拒之后不能留下半截状态").isEqualTo(0);
    }

    @Test
    @DisplayName("★ 只读库删文档 → 403 / 10003（绕过前端按钮直打接口也过不去）")
    void deleteWithoutWritePermissionIsForbidden() throws Exception {
        TestHttp.Resp r = http.delete("/api/doc/" + DOC_READONLY, zhangsan);
        assertThat(r.status()).as("9004 只授了 READ，够读不够写").isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(deletedFlag(DOC_READONLY)).as("闸门在后端，拒绝必须是真拒绝").isEqualTo(0);
    }

    @Test
    @DisplayName("删除不存在的文档 → 404 / 10004")
    void deleteUnknownDocIsNotFound() throws Exception {
        TestHttp.Resp r = http.delete("/api/doc/" + DOC_ABSENT, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    // ==================================================================
    // 八、重建索引
    // ==================================================================

    @Test
    @DisplayName("★ 重建索引：版本 +1、推回 PENDING、清空切片数与失败原因，并**真的投递**解析任务")
    void reindexResetsMetadata() throws Exception {
        STUB.clearRequests();

        TestHttp.Resp r = http.postJson("/api/doc/" + DOC_FULL + "/reindex", "", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"docId\":\"" + DOC_FULL + "\"")
                .contains("\"status\":\"PENDING\"")
                .contains("\"indexVersion\":2");

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, chunk_count, error_message, index_version FROM kb_doc WHERE id = ?", DOC_FULL);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("index_version")).as("版本用来把新旧两批切片分开").isEqualTo(2);
        assertThat(row.get("chunk_count")).as("旧版的切片数描述的不是这一版，必须清零").isEqualTo(0);
        assertThat(row.get("error_message")).as("旧版的失败原因同理").isNull();

        // 【这条断言在 2026-10-19 之前不可能存在】以前 reindex 只改元数据、不投递，
        // 文档从 FAILED 变 PENDING 之后就永远停在那儿，而没有任何测试能发现它
        // （前端看起来是"正在解析"，比直接失败更糟）。
        assertThat(STUB.requests()).as("重建索引必须真的把任务发出去，不能只改元数据").hasSize(1);
        StubHttpServer.Request sent = STUB.lastRequest();
        assertThat(sent.method()).isEqualTo("POST");
        assertThat(sent.path()).isEqualTo("/ai/ingest");
        assertThat(sent.body()).contains("\"docId\":\"" + DOC_FULL + "\"")
                .as("发出去的必须是**新**版本：库里已经是 2 了，还发 1 的话 Python 的回调也会带 1，"
                        + "被版本判据当旧版本丢掉，文档又卡在 PENDING")
                .contains("\"indexVersion\":2")
                .as("部门必须是**文档自己的**（1001），不是点按钮那个人所在的部门 —— "
                        + "顶替的后果是把文档挪进另一个部门的可见范围")
                .contains("\"deptId\":\"1001\"");

        TestHttp.Resp status = http.get("/api/doc/" + DOC_FULL + "/status", zhangsan);
        assertThat(status.body()).contains("\"progress\":0").contains("\"finished\":false");
    }

    @Test
    @DisplayName("★ 没有部门归属的历史文档 → 30003，且版本号一动都不动（否则会卡在 PENDING 出不来）")
    void reindexRefusesDocWithoutDept() throws Exception {
        // V6 之前上传的行就是 dept_id IS NULL。这种文档不能重建索引 ——
        // 拿操作者的部门顶替会把文档挪进另一个部门的可见范围。
        jdbc.update("UPDATE kb_doc SET dept_id = NULL WHERE id = ?", DOC_FULL);
        STUB.clearRequests();

        TestHttp.Resp r = http.postJson("/api/doc/" + DOC_FULL + "/reindex", "", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":30003");

        assertThat(jdbc.queryForObject("SELECT index_version FROM kb_doc WHERE id = ?", Integer.class, DOC_FULL))
                .as("拒绝必须发生在改数据**之前**：先把状态推成 PENDING 再拒绝，"
                        + "文档就卡在非终态里了（guardNotBusy 只放行终态），用户连重试都点不了")
                .isEqualTo(1);
        assertThat(STUB.requests()).as("连投递都不该发生").isEmpty();
    }

    @Test
    @DisplayName("重建索引把上次的失败原因也清掉 —— FAILED → PENDING 后 errorMessage 必须是 null")
    void reindexClearsStaleErrorMessage() throws Exception {
        TestHttp.Resp r = http.postJson("/api/doc/" + DOC_FAILED + "/reindex", "", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"indexVersion\":2");

        TestHttp.Resp status = http.get("/api/doc/" + DOC_FAILED + "/status", zhangsan);
        assertThat(status.body()).contains("\"status\":\"PENDING\"");
        assertThat(status.body()).as("上一版的失败原因是别的版本发生的事，不能挂在 PENDING 上")
                .doesNotContain("解析失败：文件损坏");
    }

    @Test
    @DisplayName("同一文档已在处理中 → 30003（同一 docId 只允许一个进行中的任务）")
    void reindexOnNonTerminalIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/doc/" + DOC_PENDING + "/reindex", "", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":30003");
        assertThat(jdbc.queryForObject("SELECT index_version FROM kb_doc WHERE id = ?", Integer.class, DOC_PENDING))
                .as("被拒时不能顺手把版本号加掉").isEqualTo(1);
    }

    @Test
    @DisplayName("★ 只读库重建索引 → 403 / 10003")
    void reindexWithoutWritePermissionIsForbidden() throws Exception {
        TestHttp.Resp r = http.postJson("/api/doc/" + DOC_READONLY + "/reindex", "", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(jdbc.queryForObject("SELECT index_version FROM kb_doc WHERE id = ?", Integer.class, DOC_READONLY))
                .as("拒绝必须是真拒绝").isEqualTo(1);
    }

    @Test
    @DisplayName("重建不存在的文档 → 404 / 10004")
    void reindexUnknownDocIsNotFound() throws Exception {
        TestHttp.Resp r = http.postJson("/api/doc/" + DOC_ABSENT + "/reindex", "", zhangsan, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    // ==================================================================
    // 九、切片原文（§3.5.11）
    // ==================================================================

    @Test
    @DisplayName("★ 取切片原文：正文/页码/标题路径原样转发，且真的打到了 kb-ai 的 /ai/segment")
    void segmentProxiesToAi() throws Exception {
        STUB.clearRequests();

        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL + "/segments/9820-1-0", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        // 这三样是引用溯源的**全部内容**：少了页码和标题路径，用户只看到一段
        // 不知道出自哪里的字，还不如不给他看。
        assertThat(r.body()).contains("\"segmentId\":\"9820-1-0\"")
                .contains("\"docId\":\"9820\"")
                .contains("\"content\":\"第 3.2 节：年假按工龄计算。\"")
                .contains("\"headingPath\":\"员工手册 > 第三章 考勤 > 3.2 年假\"")
                .contains("\"pageNo\":18");

        assertThat(STUB.requests()).as("必须真的转发一次，不能自己造一个空壳返回").hasSize(1);
        assertThat(STUB.lastRequest().method()).isEqualTo("GET");
        assertThat(STUB.lastRequest().path()).isEqualTo("/ai/segment/9820-1-0");
        assertThat(STUB.lastRequest().header("X-Internal-Token"))
                .as("原文读取必须携带配置的服务间密钥")
                .isEqualTo(environment.getRequiredProperty("kb.internal.token"));
    }

    @Test
    @DisplayName("★ segmentId 不属于这份文档 → 10001，且一次出站请求都不发")
    void segmentRejectsForeignSegmentId() throws Exception {
        STUB.clearRequests();

        // 9821-1-0 是**另一份**文档的切片。ID 里编着 docId，前缀一比就能判，
        // 不需要查任何表 —— 这正是把 docId 编进 ID 的好处（kb_doc_segment 已删）。
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL + "/segments/9821-1-0", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(STUB.requests()).as("判据命中就该直接拒，别浪费一次跨进程调用").isEmpty();
    }

    @Test
    @DisplayName("★ 前缀判据要按 'docId-' 比，不能按 'docId' —— 否则 9820 会把 98201 的切片认成自己的")
    void segmentPrefixCheckIsNotNaiveStartsWith() throws Exception {
        STUB.clearRequests();

        // "98201-1-0".startsWith("9820") == true，这条就是用来钉住那个写法错误的。
        // 按 "9820-" 比才会拒绝。判错了的后果是"能打开不属于这份文档的切片"。
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL + "/segments/98201-1-0", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(STUB.requests()).as("判据命中就该直接拒").isEmpty();
    }

    @Test
    @DisplayName("切片已失效（kb-ai 回 404）→ 10004，不能报成 40002「服务暂不可用」")
    void segmentGoneIsNotFoundNotUnavailable() throws Exception {
        // 桩对版本号 99 一律回 404 —— 模拟"重建索引之后旧引用失效"
        TestHttp.Resp r = http.get("/api/doc/" + DOC_FULL + "/segments/9820-99-0", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
        // 报 40002 会把排查的人引到"kb-ai 是不是挂了"，而真相是这条引用过期了
        assertThat(r.body()).doesNotContain("\"code\":40002");
    }

    @Test
    @DisplayName("取不存在的文档的切片 → 404 / 10004")
    void segmentUnknownDocIsNotFound() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_ABSENT + "/segments/" + DOC_ABSENT + "-1-0", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    @Test
    @DisplayName("★ 越权取切片 → 403 / 10003（界面看不见 ≠ 安全边界，接口自己也得挡）")
    void segmentWithoutReadPermissionIsForbidden() throws Exception {
        TestHttp.Resp r = http.get("/api/doc/" + DOC_HIDDEN + "/segments/" + DOC_HIDDEN + "-1-0", zhangsan);

        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /** 只出 READY 的三行、按指定字段排序的查询串 —— 三个排序用例共用，免得各写一份 */
    private static String readableSort(String sortBy, String order) {
        return "/api/doc?kbId=" + KB_RD + "&keyword=" + PREFIX + "&status=READY"
                + "&sortBy=" + sortBy + "&order=" + order + "&pageSize=100";
    }

    private String login(String username) throws Exception {
        TestHttp.Resp r = http.postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(r.status()).as("登录失败 " + username + "：" + r.body()).isEqualTo(200);
        return value(r, "token");
    }

    /**
     * 取响应体里第一个 {@code "key":"value"} 的 value。
     *
     * <p>与 {@code KbCrudWebTest} 里那个同款：Boot 4 带的是 Jackson 3（包名与 Jackson 2 不同），
     * 为几个断言引它不值当，而且 {@code TestHttp} 的既定风格就是"body 不做解析，直接搜字符串"。
     */
    private static String value(TestHttp.Resp r, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(r.body());
        assertThat(m.find()).as("响应里没有 " + key + "：" + r.body()).isTrue();
        return m.group(1);
    }

    /** 取数字字段（{@code total} 这类）。与 {@link #value} 分开，免得正则互相串味 */
    private static long totalOf(String body) {
        Matcher m = Pattern.compile("\"total\"\\s*:\\s*(\\d+)").matcher(body);
        assertThat(m.find()).as("响应里没有 total：" + body).isTrue();
        return Long.parseLong(m.group(1));
    }

    /**
     * 按出现顺序取列表里每条记录的 {@code id}。
     *
     * <p>正则要求引号包着数字，所以 {@code "kbId":"9002"} 这类字段不会被误命中
     * （{@code "kbId"} 结尾确实有 {@code d"}，但前面那个字符是 {@code I} 不是引号）。
     */
    private static List<String> docIds(String body) {
        Matcher m = Pattern.compile("\"id\"\\s*:\\s*\"(\\d+)\"").matcher(body);
        List<String> ids = new ArrayList<>();
        while (m.find()) {
            ids.add(m.group(1));
        }
        assertThat(ids).as("列表里一条都没有，是不是过滤条件写错了？" + body).isNotEmpty();
        return ids;
    }

    private int deletedFlag(long docId) {
        return jdbc.queryForObject("SELECT deleted FROM kb_doc WHERE id = ?", Integer.class, docId);
    }
}
