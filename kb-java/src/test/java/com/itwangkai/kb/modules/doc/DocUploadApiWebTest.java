package com.itwangkai.kb.modules.doc;

import com.itwangkai.kb.config.properties.StorageProperties;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /api/doc/upload}（§3.5.1）与 {@code GET /api/doc/{id}/download}（§3.5.10）
 * 的真容器 + 真 HTTP 测试。
 *
 * <p><b>为什么不是 MockMvc</b>：这里要断言的是「安全层过滤器链 + multipart 解析（容器级）+
 * 按库判 WRITE + <b>文件真的落到磁盘</b> + 元数据那一行 + <b>真的往 kb-ai 发了 /ai/ingest</b>」
 * 叠在一起的结果。MockMvc 不经过 multipart 解析器，也不会有真实字节落到磁盘上 ——
 * "文件真的存下来了"这条断言会变成在测一个 mock。
 *
 * <p><b>用真桩而不是 mock 掉 {@code AiClient}</b>：要验的恰好是"发出去的请求体里
 * {@code deptId} / {@code fileUrl} / {@code chunkSize} 是什么"。mock 掉客户端等于把
 * 要测的那一层换成替身（{@code LESSONS} 第 27 条：替身覆写一半 = 假绿）。
 * 桩还会回放两种失败（500 与 {@code accepted:false}），覆盖"投递失败要回滚"这条分支。
 *
 * <p><b>这里证不了的三件事</b>：
 * <ol>
 *   <li><b>容器层的大小闸门</b>（{@code MaxUploadSizeExceededException → 30002}）——
 *       超限时 Tomcat 在 {@code maxSwallowSize}（默认 2MB）之外会<b>直接断开连接</b>，
 *       客户端拿到的是 IOException 而不是我们的 JSON。所以那条路径无法用
 *       "传一个超大文件"来测，业务层闸门由 {@code DocUploadLimitTest} 用小上限单独覆盖。</li>
 *   <li><b>{@code extra_meta} 是 MySQL JSON 列</b> —— H2 的 JSON 列宽容得多，
 *       "非法 JSON 会让 INSERT 报错"这件事只能在真库上验证。</li>
 *   <li><b>中文文件名的 Content-Disposition 编码</b> —— 服务端按 RFC 5987 编码是确定的，
 *       但"浏览器下载后文件名对不对"取决于浏览器，测试只能断到字符串。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Sql(scripts = "classpath:sql/reset-doc-api.sql",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@DisplayName("/api/doc/upload + /download：落盘、落库、投递、失败无残留")
class DocUploadApiWebTest {

    private static final String PASSWORD = "admin123456";

    /** zhangsan(2) 自己的库：有 MANAGE，可读可写 */
    private static final long KB_RD = 9002L;
    /** 只授了 DEPT 1000 READ 的库：能读不能写 —— 上传必须 403 */
    private static final long KB_READONLY = 9004L;
    /** lisi(3) 的私有库：zhangsan 连详情都看不到 */
    private static final long KB_INVISIBLE = 9003L;

    /** zhangsan 的部门，见 schema-kbdemo.sql。断言下发给 kb-ai 的 deptId 就是它 */
    private static final String ZHANGSAN_DEPT = "1001";

    /**
     * 本类造的数据统一用这个前缀打标。
     *
     * <p>不能靠 id 段清理（文档 id 是雪花号，值域不可预测），所以按 {@code title} 前缀删。
     * 这也是为什么每个用例都显式传 {@code title} —— 不传时 title 会取文件名，
     * 清理条件就落到文件名上了，那是另一套容易漂移的东西。
     */
    private static final String TITLE_PREFIX = "UPAPI-";

    /** 桩的开关：title 里带它时回 500（模拟 kb-ai 内部报错） */
    private static final String STUB_FAIL_MARKER = "FAIL500";
    /** 桩的开关：title 里带它时回 {@code accepted:false}（模拟 Python 拒收） */
    private static final String STUB_REJECT_MARKER = "REJECTED";

    /**
     * 无部门用户（上传要被拒）。
     *
     * <p><b>为什么临时插入一个用户，而不是把 zhangsan 的 {@code dept_id} 置空</b>：
     * {@code LoginUser.deptId} 是<b>登录时从库里读出来、签进 JWT</b> 的。改库对已经
     * 签发的 token 没有任何影响 —— 那个 token 里 {@code deptId=1001} 早就固化了。
     * 所以"改库 → 再上传"这条路测不到"无部门"分支，只会得到一条本该 10001 却 200 的假绿。
     * 只有用<b>一个生来就没有部门的账号</b>去登录，JWT 里的 {@code deptId} 才是 null。
     *
     * <p>密码哈希复用种子里的同一个值（对应明文 {@code admin123456}），
     * 这样登录辅助方法不用再分一套密码。
     */
    private static final long NODEPT_USER_ID = 7777L;
    private static final String NODEPT_USERNAME = "nodeptuser";
    /** 无部门用户自己的库（owner 自动有 MANAGE），否则他对任何库都没有 WRITE 权限 */
    private static final long NODEPT_KB_ID = 7780L;
    private static final String SEED_PASSWORD_HASH = "$2b$10$EOl7.9pw4je6pFURDHYnO.UazWseUVzNQFx5LeP2L6frF8zLfHhsa";

    /** 上传用的正文。短、含中文，能同时验字节数与 UTF-8 往返 */
    private static final String CONTENT = "员工每年享有五天年假，满三年后十天。\n";

    private static final StubHttpServer STUB = startStub();

    private static StubHttpServer startStub() {
        try {
            return StubHttpServer.start(DocUploadApiWebTest::respond);
        } catch (IOException e) {
            throw new IllegalStateException("kb-ai 桩起不来", e);
        }
    }

    /**
     * 桩的应答。真实 kb-ai 的 {@code /ai/ingest} 是"异步受理"：立刻回
     * {@code {"accepted":true,"taskId":"..."}}，之后才慢慢解析并回调。
     * 这里按同一形状回 —— 如果它回了别的东西，上传用例会红，那正是想要的。
     */
    private static StubHttpServer.Answer respond(StubHttpServer.Request request) {
        String body = request.body() == null ? "" : request.body();
        if (body.contains(STUB_FAIL_MARKER)) {
            return StubHttpServer.Answer.status(500);
        }
        if (body.contains(STUB_REJECT_MARKER)) {
            return StubHttpServer.Answer.json("{\"accepted\":false,\"taskId\":\"\"}");
        }
        return StubHttpServer.Answer.json("{\"accepted\":true,\"taskId\":\"task-upapi-1\"}");
    }

    /**
     * 把出站地址指到桩上。
     *
     * <p>kbdemo profile 里 {@code kb.ai.base-url} 默认是 {@code 127.0.0.1:18000}（不通），
     * 不覆盖的话每一条上传都会以 {@code 50002} 结束 —— 那时候所有用例都红，
     * 而且失败原因看起来像"上传接口坏了"。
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

    @Autowired
    private StorageProperties storageProperties;

    @Autowired
    private KbDocMapper kbDocMapper;

    private TestHttp http;
    private String zhangsan;

    @BeforeEach
    void setUp() throws Exception {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        zhangsan = login("zhangsan");
    }

    /**
     * 用例自己造的数据自己收。
     *
     * <p><b>这里必须删两批东西，少一批就会污染别人</b>：
     * <ol>
     *   <li><b>本类上传产生的文档</b>（按 {@code title} 前缀删）—— 它们的 id 是雪花号，
     *       没法按段清。</li>
     *   <li><b>{@code @Sql} 脚本插进来的夹具 9820~9829</b>。这一点漏过一次，代价是
     *       7 条毫无关联的用例变红：{@code reset-doc-api.sql} 会插入 9820~9826，
     *       其中 <b>5 个挂在 9002</b>（9820/9821/9822 是 READY、chunk_count 合计 10，
     *       9823 FAILED、9824 PENDING）。而 {@code @Sql} 只在<b>方法之前</b>执行 ——
     *       类跑完最后一个用例后，那批夹具就留在库里了。接着 {@code KbCrudWebTest}
     *       断言 9002 的 {@code docCount == 2}，看到的却是 7；{@code readyCount} 从 1 变 4；
     *       {@code chunkCount} 从 10 变 20。失败信息离真因隔了两个测试类，
     *       是最难查的那一类红。
     *       <p>{@code DocApiWebTest} 之所以没这个问题，是因为它<b>成对使用</b>：
     *       {@code @Sql} 插、{@code @AfterEach} 删。抄它的时候只抄了插的一半。</li>
     *   <li>{@code dept_id} 由用例临时造的无部门用户与它的库，一并删掉。</li>
     * </ol>
     *
     * <p>（原来这里还要先删 {@code kb_doc_segment}，2026-10-19 那张表删掉了。）
     */
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM kb_doc WHERE title LIKE ?", TITLE_PREFIX + "%");
        jdbc.update("DELETE FROM kb_doc WHERE id >= 9820 AND id < 9830");
        jdbc.update("DELETE FROM kb_info WHERE id = ?", NODEPT_KB_ID);
        jdbc.update("DELETE FROM sys_user WHERE id = ?", NODEPT_USER_ID);
        STUB.clearRequests();
    }

    // ==================================================================
    // 一、上传成功：落盘 / 落库 / 投递，三样都要断到
    // ==================================================================

    @Test
    @DisplayName("上传成功：响应字段、库里那一行、磁盘上的文件、发给 kb-ai 的请求体，四处一致")
    void uploadPersistsAndDelivers() throws Exception {
        String title = TITLE_PREFIX + "年假制度";
        byte[] content = CONTENT.getBytes(StandardCharsets.UTF_8);
        String expectedMd5 = md5Hex(content);

        TestHttp.Resp r = upload(KB_RD, "handbook.md", content, title,
                Map.of("tags", "hr,policy", "extraMeta", "{\"k\":1}"));

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");

        // ---- 1. 响应字段（§3.5.1 的 data 表）----
        String docId = value(r, "docId");
        assertThat(docId).as("雪花 ID 在 JSON 里必须是字符串").matches("\\d+");
        assertThat(r.body()).contains("\"status\":\"PENDING\"");
        assertThat(r.body()).as("秒传没做，恒 false").contains("\"fastUpload\":false");
        assertThat(r.body()).contains("\"fileName\":\"handbook.md\"");
        assertThat(r.body()).contains("\"fileSize\":" + content.length);
        assertThat(r.body()).as("MD5 是整段比对的，不是前缀").contains("\"fileMd5\":\"" + expectedMd5 + "\"");
        assertThat(r.body()).as(".markdown 之类的后缀要归一").contains("\"fileType\":\"md\"");
        assertThat(r.body()).contains("\"indexVersion\":1");

        // ---- 2. 库里那一行 ----
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT kb_id, title, file_name, file_type, file_size, file_md5, oss_key, status,"
                        + " chunk_count, index_version, tags, extra_meta, uploaded_by"
                        + " FROM kb_doc WHERE id = ?", Long.parseLong(docId));
        assertThat(row.get("kb_id")).isEqualTo(KB_RD);
        assertThat(row.get("title")).isEqualTo(title);
        assertThat(row.get("file_name")).isEqualTo("handbook.md");
        assertThat(row.get("file_type")).isEqualTo("md");
        assertThat(((Number) row.get("file_size")).longValue()).isEqualTo(content.length);
        assertThat(row.get("file_md5")).isEqualTo(expectedMd5);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(((Number) row.get("chunk_count")).intValue()).as("上传这一刻还没有切片").isZero();
        assertThat(((Number) row.get("index_version")).intValue()).isEqualTo(1);
        assertThat(row.get("tags")).isEqualTo("hr,policy");
        assertThat(row.get("extra_meta")).as("extraMeta 原样落库，不重新序列化").isNotNull();
        assertThat(((Number) row.get("uploaded_by")).longValue()).isEqualTo(2L);

        String ossKey = (String) row.get("oss_key");
        assertThat(ossKey).as("对象键必须有值，否则下载无路可走").isNotBlank();

        // ---- 3. 文件真的在磁盘上，且字节完全一致 ----
        Path stored = storageProperties.rootPath().resolve(ossKey);
        assertThat(Files.isRegularFile(stored)).as("落盘路径 " + stored).isTrue();
        assertThat(Files.readAllBytes(stored)).as("磁盘上的字节必须与上传的完全一致").isEqualTo(content);
        assertThat(ossKey).as("键的后缀应该是归一后的类型").endsWith(".md");

        // ---- 4. 真的投递了 /ai/ingest，且请求体里每个关键字段都对 ----
        assertThat(STUB.requestCount()).as("必须恰好投递一次").isEqualTo(1);
        StubHttpServer.Request ingest = STUB.lastRequest();
        assertThat(ingest.method()).isEqualTo("POST");
        assertThat(ingest.path()).isEqualTo("/ai/ingest");
        assertThat(ingest.body()).contains("\"docId\":\"" + docId + "\"");
        assertThat(ingest.body()).contains("\"kbId\":\"" + KB_RD + "\"");
        assertThat(ingest.body()).contains("\"fileType\":\"md\"");
        assertThat(ingest.body()).contains("\"indexVersion\":1");
        assertThat(ingest.body()).as("切片的部门归属 = 上传人的部门")
                .contains("\"deptId\":\"" + ZHANGSAN_DEPT + "\"");
        assertThat(ingest.body()).as("回调地址是相对路径，由 kb-ai 自己拼 base（待定项 ⑩）")
                .contains("\"callbackUrl\":\"/internal/ai/callback/ingest\"");
        assertThat(ingest.body()).as("切片参数来自知识库配置，不是写死的默认值")
                .contains("\"chunkSize\":" + kbChunkSize(KB_RD));
        // fileUrl 必须是 kb-ai 认得的那种形态，且指向刚写下的那个对象
        assertThat(ingest.body()).as("本地实现给 file:// 地址，kb-ai 的 parse.py 认这一种")
                .contains("\"fileUrl\":\"file://");
        assertThat(ingest.body()).as("地址必须指向刚写的那个对象键").contains(ossKey);
    }

    @Test
    @DisplayName("大写的后缀也能识别（REPORT.PDF → pdf），file_type 归一成小写")
    void uppercaseExtensionIsNormalized() throws Exception {
        String title = TITLE_PREFIX + "大写的后缀";
        TestHttp.Resp r = upload(KB_RD, "REPORT.PDF", "%PDF-1.4 fake".getBytes(StandardCharsets.UTF_8),
                title, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"fileType\":\"pdf\"");
        assertThat(jdbc.queryForObject("SELECT file_type FROM kb_doc WHERE title = ?",
                String.class, title)).isEqualTo("pdf");
    }

    @Test
    @DisplayName("不传 title 时取文件名（§3.5.1「默认取文件名」，带后缀）")
    void titleDefaultsToFileName() throws Exception {
        // 文件名带 UPAPI- 前缀：本用例不传 title，落库后 title = 文件名，
        // 前缀才能让 @AfterEach 的 title LIKE 'UPAPI-%' 清理命中它。
        // 语义仍然是"title 取文件名"，只是这个文件名恰好带前缀。
        String fileName = TITLE_PREFIX + "notes.txt";
        TestHttp.Resp r = upload(KB_RD, fileName, CONTENT.getBytes(StandardCharsets.UTF_8),
                null, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT title FROM kb_doc WHERE file_name = ?",
                String.class, fileName)).isEqualTo(fileName);
    }

    // ==================================================================
    // 二、重复上传提醒（30006）：提醒级，不是闸门
    // ==================================================================

    @Test
    @DisplayName("同库同内容（改个标题也算同一份）→ 30006，提示带已有标题，且什么都没留下")
    void duplicateSameContentIsFlagged() throws Exception {
        byte[] content = CONTENT.getBytes(StandardCharsets.UTF_8);
        String name = TITLE_PREFIX + "handbook.md";
        upload(KB_RD, name, content, TITLE_PREFIX + "第一份", Map.of());

        long requestsBefore = STUB.requestCount();
        long docsBefore = countDocsWithTitlePrefix();
        long filesBefore = storageFileCount();

        // 故意换个文件名：判重只看内容 MD5，改了名照样命中
        TestHttp.Resp r = upload(KB_RD, TITLE_PREFIX + "renamed.md", content, TITLE_PREFIX + "第二份", Map.of());

        assertThat(r.status()).as("业务码走 HTTP 200 + code").isEqualTo(200);
        assertThat(r.body()).contains("\"code\":30006");
        assertThat(r.body()).as("提示里带已有文档的标题，用户才知道撞的是哪一份").contains("第一份");
        assertThat(countDocsWithTitlePrefix()).as("提醒拒绝后不该落第二行").isEqualTo(docsBefore);
        assertThat(storageFileCount()).as("拒绝发生在写盘之前，磁盘上不该多文件").isEqualTo(filesBefore);
        assertThat(STUB.requestCount()).as("被提醒拦下的第二次上传不该再投递").isEqualTo(requestsBefore);
    }

    @Test
    @DisplayName("同名但内容不同（新版文档）不算重复 —— 直接放行，不弹提醒")
    void sameNameDifferentContentIsAllowed() throws Exception {
        String name = TITLE_PREFIX + "report.txt";
        upload(KB_RD, name, "第一版内容".getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "第一份", Map.of());
        int requestsBefore = STUB.requestCount();

        TestHttp.Resp r = upload(KB_RD, name, "完全不同的第二版内容".getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "第二份", Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");
        assertThat(countDocsWithTitlePrefix()).as("两份都在（同名不同内容 = 两个文档）").isEqualTo(2);
        assertThat(STUB.requestCount()).as("第二份照样投递解析").isEqualTo(requestsBefore + 1);
    }

    @Test
    @DisplayName("确认重复：allowDuplicate=true 放行，落两份、各投一次解析")
    void allowDuplicateForcesUpload() throws Exception {
        String name = TITLE_PREFIX + "policy.md";
        byte[] content = CONTENT.getBytes(StandardCharsets.UTF_8);

        upload(KB_RD, name, content, TITLE_PREFIX + "第一份", Map.of());
        assertThat(STUB.requestCount()).isEqualTo(1);

        TestHttp.Resp r = upload(KB_RD, name, content, TITLE_PREFIX + "第二份",
                Map.of("allowDuplicate", "true"));

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");
        assertThat(countDocsWithTitlePrefix()).as("确认后两份都在").isEqualTo(2);
        assertThat(STUB.requestCount()).as("第二份也要真的投递解析").isEqualTo(2);
    }

    @Test
    @DisplayName("查重按库隔离：同一内容在另一个库里不算重复")
    void duplicateIsScopedToKb() throws Exception {
        byte[] content = CONTENT.getBytes(StandardCharsets.UTF_8);
        upload(KB_RD, TITLE_PREFIX + "one.md", content, TITLE_PREFIX + "库内一份", Map.of());

        // 9001 是另一个知识库（INTERNAL）。同一 MD5，但库不同 → 不该命中。
        KbDoc duplicate = kbDocMapper.selectDuplicate(9001L, md5Hex(content));
        assertThat(duplicate).as("查重条件的 kb_id 必须是 AND，不能漏成全库查").isNull();
    }

    // ==================================================================
    // 二、拒绝路径：都要做到"什么都没留下"
    // ==================================================================

    @Test
    @DisplayName("不支持的格式 → 30001，且库里一行都没有")
    void unsupportedTypeIsRejected() throws Exception {
        TestHttp.Resp r = upload(KB_RD, "slides.pptx", CONTENT.getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "PPT", Map.of());

        assertThat(r.status()).as("30002/30001 这类业务码是 HTTP 200 + 业务码").isEqualTo(200);
        assertThat(r.body()).contains("\"code\":30001");
        assertThat(countDocsWithTitlePrefix()).as("校验在写盘和落库之前，不该留下任何记录").isZero();
        assertThat(STUB.requestCount()).as("被拒绝的上传不该投递").isZero();
    }

    @Test
    @DisplayName(".doc 单独拒绝，文案要告诉用户另存为 .docx（不是笼统的「不支持」）")
    void legacyDocIsRejectedWithActionableMessage() throws Exception {
        TestHttp.Resp r = upload(KB_RD, "old.doc", CONTENT.getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "老格式", Map.of());

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":30001");
        assertThat(r.body()).as("用户得知道下一步该做什么").contains("docx");
    }

    @Test
    @DisplayName("空文件 → 10001，不落库")
    void emptyFileIsRejected() throws Exception {
        TestHttp.Resp r = upload(KB_RD, "empty.txt", new byte[0], TITLE_PREFIX + "空的", Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(countDocsWithTitlePrefix()).isZero();
    }

    @Test
    @DisplayName("extraMeta 不是合法 JSON → 10001，且**没有写盘**（否则会留下孤儿文件）")
    void illegalExtraMetaIsRejectedBeforeWriting() throws Exception {
        TestHttp.Resp r = upload(KB_RD, "meta.md", CONTENT.getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "坏JSON", Map.of("extraMeta", "{不是 JSON"));

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(countDocsWithTitlePrefix()).isZero();
        // 写盘发生在落库之前，所以"没有记录"还不够 —— 还要确认磁盘上没多出文件。
        // 判据：storage 根下的文件数在上传前后不变。
        assertThat(storageFileCount()).as("校验必须先于写盘").isEqualTo(storageFileCountBefore());
    }

    @Test
    @DisplayName("没有 WRITE 权限的库（9004 只有 READ）→ 403 / 10003")
    void uploadOnReadOnlyKbIsForbidden() throws Exception {
        TestHttp.Resp r = upload(KB_READONLY, "a.md", CONTENT.getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "只读库", Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(countDocsWithTitlePrefix()).isZero();
    }

    @Test
    @DisplayName("看不见的库（9003 是 lisi 的私有库）→ 403 / 10003，不泄漏「这个库存在」")
    void uploadOnInvisibleKbIsForbidden() throws Exception {
        TestHttp.Resp r = upload(KB_INVISIBLE, "a.md", CONTENT.getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "别人的库", Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(countDocsWithTitlePrefix()).isZero();
    }

    @Test
    @DisplayName("上传人没有部门 → 10001 并说明原因（切片缺部门归属就无法参与检索过滤）")
    void uploadWithoutDeptIsRejected() throws Exception {
        // 造一个生来就没有部门的用户，并用它建一个自己的库（owner 自动 MANAGE）。
        // 改 zhangsan 的 dept_id 没用：deptId 是登录时签进 JWT 的，改库对已签发的 token 无效。
        jdbc.update("INSERT INTO sys_user (id, username, password, nickname, dept_id, roles, status)"
                        + " VALUES (?, ?, ?, ?, NULL, 'USER', 1)",
                NODEPT_USER_ID, NODEPT_USERNAME, SEED_PASSWORD_HASH, "无部门");
        jdbc.update("INSERT INTO kb_info (id, name, code, visibility, chunk_size, chunk_overlap, owner_id)"
                        + " VALUES (?, '无部门私有库', 'nodept-kb', 'PRIVATE', 500, 75, ?)",
                NODEPT_KB_ID, NODEPT_USER_ID);
        String noDeptToken = login(NODEPT_USERNAME);

        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("kbId", String.valueOf(NODEPT_KB_ID));
        fields.put("title", TITLE_PREFIX + "无部门");
        TestHttp.Resp r = http.postMultipart("/api/doc/upload", noDeptToken, fields, "file",
                "nodept.md", CONTENT.getBytes(StandardCharsets.UTF_8));

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(r.body()).as("要告诉用户这是管理员能修的问题").contains("部门");
        assertThat(countDocsWithTitlePrefix()).isZero();
    }

    // ==================================================================
    // 三、投递失败：必须回滚到"什么都没发生"
    // ==================================================================

    @Test
    @DisplayName("kb-ai 回 500 → 50002，并且**记录撤回、文件删掉**（不留一个永远 PENDING 的半成品）")
    void deliveryFailureRollsEverythingBack() throws Exception {
        String title = TITLE_PREFIX + STUB_FAIL_MARKER;
        TestHttp.Resp r = upload(KB_RD, "boom.md", CONTENT.getBytes(StandardCharsets.UTF_8),
                title, Map.of());

        assertThat(r.status()).as("50002 是业务码，HTTP 仍是 200").isEqualTo(200);
        assertThat(r.body()).contains("\"code\":50002");
        // 回滚是**逻辑删除**：那行还在库里（deleted=1），但列表看不到它。
        // 断言"deleted=1"而不是"title 查无此行"—— 后者会漏掉"根本没回滚、只是没插成功"的假绿。
        assertThat(jdbc.queryForObject(
                "SELECT deleted FROM kb_doc WHERE title = ?", Integer.class, title))
                .as("投递失败后记录必须被撤回（逻辑删除）").isEqualTo(1);
        assertThat(storageFileCount()).as("文件也要删掉，不许留孤儿").isEqualTo(storageFileCountBefore());
    }

    @Test
    @DisplayName("kb-ai 回 accepted=false → 同样 50002 并回滚（「受理了」和「没受理」不能都当成功）")
    void rejectedIngestAlsoRollsBack() throws Exception {
        String title = TITLE_PREFIX + STUB_REJECT_MARKER;
        TestHttp.Resp r = upload(KB_RD, "rej.md", CONTENT.getBytes(StandardCharsets.UTF_8),
                title, Map.of());

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":50002");
        assertThat(jdbc.queryForObject(
                "SELECT deleted FROM kb_doc WHERE title = ?", Integer.class, title)).isEqualTo(1);
        assertThat(storageFileCount()).isEqualTo(storageFileCountBefore());
    }

    // ==================================================================
    // 四、下载
    // ==================================================================

    @Test
    @DisplayName("下载：字节与上传的完全一致，Content-Length 精确，Content-Disposition 带两份文件名")
    void downloadReturnsOriginalBytes() throws Exception {
        byte[] content = CONTENT.getBytes(StandardCharsets.UTF_8);
        TestHttp.Resp up = upload(KB_RD, "download-me.md", content,
                TITLE_PREFIX + "下载靶子", Map.of());
        String docId = value(up, "docId");

        TestHttp.BinaryResp down = http.getBinary("/api/doc/" + docId + "/download", zhangsan);

        assertThat(down.status()).isEqualTo(200);
        assertThat(down.body()).as("下载回来的字节必须与上传的逐字节相同").isEqualTo(content);
        assertThat(down.header("Content-Length")).as("长度精确，浏览器才有进度条")
                .isEqualTo(String.valueOf(content.length));
        assertThat(down.header("Content-Type")).startsWith("text/markdown");

        String disposition = down.header("Content-Disposition");
        assertThat(disposition).as("必须是 attachment，不然会被浏览器内联打开").startsWith("attachment;");
        assertThat(disposition).as("ASCII 兜底那份").contains("filename=\"download-me.md\"");
        assertThat(disposition).as("RFC 5987 那份给现代浏览器").contains("filename*=UTF-8''download-me.md");
    }

    @Test
    @DisplayName("★ 删除文档会把对象文件一起删掉（不是只删库表 —— 否则磁盘只增不减）")
    void deleteRemovesStoredFile() throws Exception {
        TestHttp.Resp up = upload(KB_RD, "to-delete.md", CONTENT.getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "删除靶子", Map.of());
        String docId = value(up, "docId");
        long id = Long.parseLong(docId);

        String ossKey = jdbc.queryForObject("SELECT oss_key FROM kb_doc WHERE id = ?", String.class, id);
        Path stored = storageProperties.rootPath().resolve(ossKey).normalize();
        assertThat(Files.isRegularFile(stored)).as("上传成功后文件应当真的落盘：" + stored).isTrue();

        // guardNotBusy 只允许删终态文档，所以先把状态推到 READY（模拟回调已到）
        jdbc.update("UPDATE kb_doc SET status = 'READY' WHERE id = ?", id);

        TestHttp.Resp r = http.delete("/api/doc/" + docId, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);

        // AfterCommit 把这个删除放在事务提交之后，而 HTTP 响应是在提交之后才返回的，
        // 所以到这里文件必须已经不在了。
        assertThat(Files.exists(stored)).as("文件必须跟着删掉，否则磁盘只增不减").isFalse();
        assertThat(jdbc.queryForObject("SELECT deleted FROM kb_doc WHERE id = ?", Integer.class, id))
                .as("库里是逻辑删除（行留着，补偿任务还能照着 oss_key 找孤儿）").isEqualTo(1);
    }

    @Test
    @DisplayName("下载中文文件名：filename* 里是百分号编码，filename 那份降级成下划线")
    void downloadEncodesChineseFileName() throws Exception {
        TestHttp.Resp up = upload(KB_RD, "员工手册.md", CONTENT.getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "中文名", Map.of());
        String docId = value(up, "docId");

        TestHttp.BinaryResp down = http.getBinary("/api/doc/" + docId + "/download", zhangsan);

        assertThat(down.status()).isEqualTo(200);
        String disposition = down.header("Content-Disposition");
        // "员工手册" 的 UTF-8 百分号编码
        assertThat(disposition).contains("filename*=UTF-8''%E5%91%98%E5%B7%A5%E6%89%8B%E5%86%8C.md");
        assertThat(disposition).as("ASCII 那份不该出现裸中文（老客户端会乱码）")
                .contains("filename=\"____.md\"");
    }

    @Test
    @DisplayName("★ 文件名里的空格编码成 %20，不是 +（URLEncoder 的坑；不换回来的话下载后文件名变 abc+def）")
    void downloadEncodesSpaceAsPercent20() throws Exception {
        TestHttp.Resp up = upload(KB_RD, "员工 手册.md", CONTENT.getBytes(StandardCharsets.UTF_8),
                TITLE_PREFIX + "带空格的中文名", Map.of());
        String docId = value(up, "docId");

        TestHttp.BinaryResp down = http.getBinary("/api/doc/" + docId + "/download", zhangsan);

        assertThat(down.status()).isEqualTo(200);
        String disposition = down.header("Content-Disposition");
        assertThat(disposition)
                .as("RFC 5987 里 + 是字面的加号，空格必须是 %20")
                .contains("filename*=UTF-8''%E5%91%98%E5%B7%A5%20%E6%89%8B%E5%86%8C.md");
        assertThat(disposition).as("一旦出现 '员工+' 就说明忘了把 + 换回 %20")
                .doesNotContain("%E5%91%98%E5%B7%A5+");
        assertThat(disposition).as("空格在 ASCII 兜底那份里原样保留（它是可打印字符）")
                .contains("filename=\"__ __.md\"");
    }

    @Test
    @DisplayName("下载看不见的文档 → 403 / 10003（权限在取流之前判）")
    void downloadOfInvisibleDocIsForbidden() throws Exception {
        // 9826 挂在 9003（lisi 的私有库），见 reset-doc-api.sql
        TestHttp.BinaryResp r = http.getBinary("/api/doc/9826/download", zhangsan);

        assertThat(r.status()).as(new String(r.body(), StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).contains("\"code\":10003");
    }

    @Test
    @DisplayName("下载不存在的文档 → 404 / 10004")
    void downloadOfAbsentDocIsNotFound() throws Exception {
        TestHttp.BinaryResp r = http.getBinary("/api/doc/9899/download", zhangsan);

        assertThat(r.status()).isEqualTo(404);
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).contains("\"code\":10004");
    }

    @Test
    @DisplayName("文档没有对象键（上传接口落地前的历史数据）→ 404 / 10004 并说清原因")
    void downloadWithoutOssKeyIsNotFound() throws Exception {
        // 9821 是 READY 的种子文档，但没有 oss_key —— 本接口落地之前的数据都长这样。
        // （原来是拿 9820 做这个靶子的，2026-10-19 起 9820 必须带 oss_key：
        //   它同时是"重建索引会真的投递"那条用例的靶子，而投递要先取文件地址。）
        assertThat(jdbc.queryForObject("SELECT oss_key FROM kb_doc WHERE id = 9821", String.class))
                .as("前提：这个夹具确实没有 oss_key").isNull();

        TestHttp.BinaryResp r = http.getBinary("/api/doc/9821/download", zhangsan);

        assertThat(r.status()).isEqualTo(404);
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).contains("\"code\":10004");
        assertThat(new String(r.body(), StandardCharsets.UTF_8))
                .as("不能说「文档不存在」—— 它存在，只是文件没有").contains("原始文件");
    }

    @Test
    @DisplayName("未登录下载 → 401 / 10002（安全层先于 MVC）")
    void anonymousDownloadIsUnauthorized() throws Exception {
        TestHttp.BinaryResp r = http.getBinary("/api/doc/9820/download", null);

        assertThat(r.status()).isEqualTo(401);
        assertThat(new String(r.body(), StandardCharsets.UTF_8)).contains("\"code\":10002");
    }

    // ==================================================================
    // 五、工具
    // ==================================================================

    /** 发一次上传。{@code title} 传 null 表示"这个字段根本不带"（等于前端没填） */
    private TestHttp.Resp upload(long kbId, String fileName, byte[] content, String title,
                                 Map<String, String> extraFields) throws Exception {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("kbId", String.valueOf(kbId));
        if (title != null) {
            fields.put("title", title);
        }
        fields.putAll(extraFields);
        return http.postMultipart("/api/doc/upload", zhangsan, fields, "file", fileName, content);
    }

    private long countDocsWithTitlePrefix() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM kb_doc WHERE title LIKE ?",
                Long.class, TITLE_PREFIX + "%");
        return count == null ? 0 : count;
    }

    /**
     * storage 根下的**普通文件**数（递归）。
     *
     * <p>用来断言"被拒绝 / 被回滚的上传没有在磁盘上留下东西"。
     * 数文件而不是比目录内容：UUID 键每次都不同，内容比对没有意义，而数量是确定的。
     *
     * <p>目录不存在时返回 0 —— 第一个用例跑之前那个目录确实还不存在。
     */
    private long storageFileCount() {
        Path root = storageProperties.rootPath();
        if (!Files.isDirectory(root)) {
            return 0;
        }
        try (var paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile).count();
        } catch (IOException e) {
            throw new IllegalStateException("统计存储目录失败：" + root, e);
        }
    }

    /**
     * 相对基线：在每个拒绝/回滚用例**之前**读一次。
     *
     * <p>不能直接断言 {@code == 0}：同一个 JVM 里别的用例（以及别的测试类）已经往这个目录
     * 写过文件，它们不会互相清理。用"前后不变"来表达"这次操作没写盘"，语义准确且与顺序无关。
     */
    private long storageCountBaseline;

    /**
     * 每个用例开始时记一次基线。
     *
     * <p>放在 {@code @BeforeEach} 里而不是在用例内部临时读：用例内部读两次之间
     * 会夹着"真正该写盘"的调用，很容易把基线读在自己要测的那次写之后。
     */
    @BeforeEach
    void recordStorageBaseline() {
        storageCountBaseline = storageFileCount();
    }

    private long storageFileCountBefore() {
        return storageCountBaseline;
    }

    private int kbChunkSize(long kbId) {
        Integer size = jdbc.queryForObject("SELECT chunk_size FROM kb_info WHERE id = ?",
                Integer.class, kbId);
        return size == null ? 0 : size;
    }

    private static String md5Hex(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(content));
    }

    private String login(String username) throws Exception {
        TestHttp.Resp r = http.postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(r.status()).as("登录失败 " + username + "：" + r.body()).isEqualTo(200);
        return value(r, "token");
    }

    private static String value(TestHttp.Resp r, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(r.body());
        assertThat(m.find()).as("响应里没有 " + key + "：" + r.body()).isTrue();
        return m.group(1);
    }
}
