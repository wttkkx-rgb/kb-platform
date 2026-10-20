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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分片上传三件套（§3.5.2 / §3.5.3 / §3.5.4）的真容器 + 真 HTTP 测试。
 *
 * <p><b>为什么这些用例非真 HTTP 不可</b>：这条链路上有三处只有真请求才成立 ——
 * <ol>
 *   <li>{@code PUT chunk} 的 {@code consumes = application/octet-stream}：
 *       它决定了"少一个 Content-Type 就 415"。MockMvc 里这个头很容易碰巧带上，
 *       于是"客户端到底该怎么发"这件事没被验到。</li>
 *   <li>{@code Content-Length}：服务端拿它和"该片应有的字节数"比对。这是
 *       {@code HttpServletRequest} 级别的信息，只有真请求有。</li>
 *   <li>分片落在<b>磁盘</b>上：断点续传的正确性最终体现为"那些文件在不在"，
 *       断言必须是文件系统的事实，不是内存里的一个 Map。</li>
 * </ol>
 *
 * <p><b>靶子数据</b>复用 {@code reset-doc-api.sql} 的种子：9002 的 owner 是 zhangsan
 * （能写），9004 只授了 READ（能读不能写）。这两件事让"权限"那几条有真实靶子。
 *
 * <p><b>kb-ai 用桩</b>：{@code complete} 成功之后要投 {@code /ai/ingest}，
 * 没有桩的话每条成功用例都会以 {@code 50002} 结束，而失败原因看起来像"合并接口坏了"。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Sql(scripts = "classpath:sql/reset-doc-api.sql",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@DisplayName("/api/doc/upload/**：分片上传的 init / chunk / complete")
class DocMultipartApiWebTest {

    private static final String PASSWORD = "admin123456";

    /** zhangsan 的私有库（owner），有 MANAGE → WRITE */
    private static final long KB_OWNED = 9002L;
    /** 只授了 DEPT 1000 READ 的库：zhangsan 能读、不能写 */
    private static final long KB_READONLY = 9004L;

    /** 本类造的文档都带这个标题前缀，收尾按它清（雪花 id 没法用固定区段清） */
    private static final String TITLE_PREFIX = "MPTEST-";

    /** 12 字节正文切 3 片，每片 4 字节。够小、够快，又能真的体现"多片拼接" */
    private static final byte[] CONTENT = "AAAABBBBCCCC".getBytes(StandardCharsets.UTF_8);
    private static final int CHUNK_SIZE = 4;
    private static final int CHUNK_TOTAL = 3;

    /** 分片暂存区（与 application-kbdemo.yml 的 kb.storage.staging-root 一致） */
    private static final Path STAGING = Path.of("target", "test-uploads");
    /** 对象存储根（同上，kb.storage.root） */
    private static final Path STORAGE = Path.of("target", "test-storage");

    private static final Pattern UPLOAD_ID =
            Pattern.compile("\"uploadId\":\"([^\"]+)\"");
    private static final Pattern DOC_ID =
            Pattern.compile("\"docId\":\"(\\d+)\"");

    private static final StubHttpServer STUB = startStub();

    private static StubHttpServer startStub() {
        try {
            return StubHttpServer.start(request ->
                    StubHttpServer.Answer.json("{\"accepted\":true,\"taskId\":\"task-mp-1\"}"));
        } catch (IOException e) {
            throw new IllegalStateException("kb-ai 桩起不来", e);
        }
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
    /** 只授 READ 的账号（admin 对 9004 的授权是给部门 1000 的，zhangsan 在 1001） */
    private String lisi;

    @BeforeEach
    void setUp() throws Exception {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        zhangsan = login("zhangsan");
        lisi = login("lisi");
        // 暂存区必须是干净的：上一个用例留下的会话会让"uploadedParts 是空数组"这类断言
        // 变成看别人的数据。整个目录删掉再建，比逐个删更不容易漏。
        deleteTree(STAGING);
        Files.createDirectories(STAGING);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM kb_doc WHERE title LIKE 'MPTEST%'");
    }

    // ==================================================================
    // 一、init
    // ==================================================================

    @Test
    @DisplayName("init：正常参数 → 200 + uploadId，fastUpload 恒 false，首次 uploadedParts 为空")
    void initReturnsUploadId() throws Exception {
        TestHttp.Resp r = http.postJson("/api/doc/upload/init", initJson(9002L, md5Of(CONTENT)), zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");
        assertThat(r.body()).contains("\"fastUpload\":false");
        assertThat(r.body()).contains("\"uploadedParts\":[]");
        // docId 只在秒传时才有；没做秒传就该是 null，而不是"回一个空串"
        assertThat(r.body()).contains("\"docId\":null");
        assertThat(uploadIdOf(r)).matches("[0-9a-f-]{36}");
    }

    @Test
    @DisplayName("init：片数与 fileSize/chunkSize 对不上 → 400 / 10001，且说清应该是几片")
    void initRejectsWrongChunkTotal() throws Exception {
        String body = """
                {"kbId":"9002","fileName":"a.md","fileSize":12,"fileMd5":"%s",
                 "chunkSize":4,"chunkTotal":2}
                """.formatted(md5Of(CONTENT));

        TestHttp.Resp r = http.postJson("/api/doc/upload/init", body, zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        // 只报"分片数不对"没法排查；必须说清按这组 fileSize/chunkSize 应该是几片
        assertThat(r.body()).contains("应该是 3 片");
    }

    @Test
    @DisplayName("init：fileMd5 不是 32 位十六进制 → 400 / 10001（别等到 complete 才说不符）")
    void initRejectsMalformedMd5() throws Exception {
        TestHttp.Resp r = http.postJson("/api/doc/upload/init", initJson(9002L, "not-a-md5"), zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("fileMd5 必须是 32 位十六进制");
    }

    @Test
    @DisplayName("init：.doc 在这里就被拒 → 30001（不等到传完 50MB）")
    void initRejectsLegacyDocEarly() throws Exception {
        String body = """
                {"kbId":"9002","fileName":"old.doc","fileSize":12,"fileMd5":"%s",
                 "chunkSize":4,"chunkTotal":3}
                """.formatted(md5Of(CONTENT));

        TestHttp.Resp r = http.postJson("/api/doc/upload/init", body, zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":30001");
        assertThat(r.body()).contains("docx");
    }

    @Test
    @DisplayName("init：fileSize = 0 → 400 / 10001")
    void initRejectsEmptyFile() throws Exception {
        String body = """
                {"kbId":"9002","fileName":"empty.md","fileSize":0,"fileMd5":"%s",
                 "chunkSize":4,"chunkTotal":1}
                """.formatted(md5Of(CONTENT));

        TestHttp.Resp r = http.postJson("/api/doc/upload/init", body, zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("文件大小必须大于 0");
    }

    @Test
    @DisplayName("init：只有 READ 的库 → 403 / 10003（界面藏了按钮不算，闸门在后端）")
    void initOnReadOnlyKbIsForbidden() throws Exception {
        TestHttp.Resp r = http.postJson("/api/doc/upload/init",
                initJson(KB_READONLY, md5Of(CONTENT)), zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
    }

    // ==================================================================
    // 二、chunk
    // ==================================================================

    @Test
    @DisplayName("chunk：三片都收下 → 每片 200 + received=true，分片真的落到磁盘")
    void chunksAreStoredOnDisk() throws Exception {
        String uploadId = init(zhangsan);

        for (int part = 1; part <= CHUNK_TOTAL; part++) {
            TestHttp.Resp r = http.putBytes(chunkPath(uploadId, part), zhangsan, partBytes(part));
            assertThat(r.status()).as("part " + part + " → " + r.body()).isEqualTo(200);
            assertThat(r.body()).contains("\"partNumber\":" + part);
            assertThat(r.body()).contains("\"received\":true");
        }

        // 断言的是文件系统的事实：断点续传靠的就是"这些文件在"
        Path parts = STAGING.resolve(uploadId).resolve("parts");
        assertThat(parts.resolve("1.part")).exists();
        assertThat(parts.resolve("2.part")).exists();
        assertThat(parts.resolve("3.part")).exists();
        assertThat(Files.readAllBytes(parts.resolve("2.part"))).isEqualTo(partBytes(2));
    }

    @Test
    @DisplayName("chunk：partNumber 越界 → 400 / 10001")
    void chunkNumberOutOfRangeIsRejected() throws Exception {
        String uploadId = init(zhangsan);

        TestHttp.Resp r = http.putBytes(chunkPath(uploadId, 4), zhangsan, partBytes(1));

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("partNumber 必须在 1 ~ 3 之间");
    }

    @Test
    @DisplayName("chunk：字节数与这一片应有的长度不符 → 400 / 10001（就地拒，别等到合并时 MD5 不符）")
    void chunkWithWrongLengthIsRejected() throws Exception {
        String uploadId = init(zhangsan);

        TestHttp.Resp r = http.putBytes(chunkPath(uploadId, 1), zhangsan, "AA".getBytes(StandardCharsets.UTF_8));

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        // 这一片不该被留下 —— 半个分片会让合并时总长度少 2 字节，最后报成"MD5 不符"
        assertThat(STAGING.resolve(uploadId).resolve("parts").resolve("1.part")).doesNotExist();
    }

    @Test
    @DisplayName("chunk：重复上传同一序号 = 覆盖，且内容以最后一次为准")
    void reuploadingSamePartOverwrites() throws Exception {
        String uploadId = init(zhangsan);

        http.putBytes(chunkPath(uploadId, 1), zhangsan, "XXXX".getBytes(StandardCharsets.UTF_8));
        TestHttp.Resp r = http.putBytes(chunkPath(uploadId, 1), zhangsan, partBytes(1));

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(Files.readAllBytes(STAGING.resolve(uploadId).resolve("parts").resolve("1.part")))
                .isEqualTo(partBytes(1));
    }

    @Test
    @DisplayName("chunk：拿别人的 uploadId → 403 / 10003（会话绑定发起人，不是“知道就能用”）")
    void chunkOnForeignSessionIsForbidden() throws Exception {
        String uploadId = init(zhangsan);

        TestHttp.Resp r = http.putBytes(chunkPath(uploadId, 1), lisi, partBytes(1));

        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(STAGING.resolve(uploadId).resolve("parts").resolve("1.part")).doesNotExist();
    }

    @Test
    @DisplayName("chunk：uploadId 不是 UUID 形态 → 404 / 10004（不是 500，也不当它是“随便一个目录”）")
    void malformedUploadIdIsNotFound() throws Exception {
        TestHttp.Resp r = http.putBytes("/api/doc/upload/not-a-uuid/chunk?partNumber=1",
                zhangsan, partBytes(1));

        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    // ==================================================================
    // 三、complete
    // ==================================================================

    @Test
    @DisplayName("complete：三片齐 → 200 + PENDING，真库落一行、磁盘有一份、staging 会话消失")
    void completeCreatesDocument() throws Exception {
        String uploadId = init(zhangsan);
        for (int part = 1; part <= CHUNK_TOTAL; part++) {
            http.putBytes(chunkPath(uploadId, part), zhangsan, partBytes(part));
        }

        TestHttp.Resp r = http.postJson("/api/doc/upload/" + uploadId + "/complete",
                "{\"fileMd5\":\"" + md5Of(CONTENT) + "\"}", zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");
        assertThat(r.body()).contains("\"status\":\"PENDING\"");
        long docId = docIdOf(r);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT title, file_name, file_type, file_size, file_md5, oss_key, status, "
                        + "index_version, dept_id FROM kb_doc WHERE id = ?", docId);
        assertThat(row.get("title")).isEqualTo(TITLE_PREFIX + "分片文档");
        assertThat(row.get("file_name")).isEqualTo("handbook.md");
        assertThat(row.get("file_type")).isEqualTo("md");
        assertThat(((Number) row.get("file_size")).longValue()).isEqualTo(CONTENT.length);
        assertThat(row.get("file_md5")).isEqualTo(md5Of(CONTENT));
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(((Number) row.get("index_version")).intValue()).isEqualTo(1);
        // 部门归属来自**建会话时**的上传者（zhangsan → 1001），不是"合并那一刻"的
        assertThat(((Number) row.get("dept_id")).longValue()).isEqualTo(1001L);

        // 存储里那份字节必须是拼起来的原文，而不是"某一片"或者"空文件"
        String ossKey = (String) row.get("oss_key");
        assertThat(ossKey).isNotBlank();
        assertThat(Files.readAllBytes(STORAGE.resolve(ossKey))).isEqualTo(CONTENT);

        // 会话用完就该消失：留着会让下次 init 扫到一堆过期目录
        assertThat(STAGING.resolve(uploadId)).doesNotExist();
    }

    @Test
    @DisplayName("complete：缺片 → 400 / 10001，且说清还缺哪几片")
    void completeWithMissingPartsIsRejected() throws Exception {
        String uploadId = init(zhangsan);
        http.putBytes(chunkPath(uploadId, 1), zhangsan, partBytes(1));
        http.putBytes(chunkPath(uploadId, 2), zhangsan, partBytes(2));

        TestHttp.Resp r = http.postJson("/api/doc/upload/" + uploadId + "/complete",
                "{\"fileMd5\":\"" + md5Of(CONTENT) + "\"}", zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("分片不全");
        assertThat(r.body()).contains("[3]");
        // 文档不该被造出来
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_doc WHERE title LIKE 'MPTEST%'", Integer.class)).isZero();
    }

    @Test
    @DisplayName("★ complete：合并后 MD5 不符 → 400 / 10001，且**分片保留**（重传那一片就行）")
    void completeKeepsChunksWhenMd5Mismatches() throws Exception {
        // 故意登记一个错误的 MD5，分片本身是对的 → 合并后算出来对不上
        String uploadId = init(zhangsan, "00000000000000000000000000000000");
        for (int part = 1; part <= CHUNK_TOTAL; part++) {
            http.putBytes(chunkPath(uploadId, part), zhangsan, partBytes(part));
        }
        // 靶子要按"增量"比，不能断言"存储里一个 .md 都没有"：
        // target/test-storage 是本模块所有用例共用的一棵树，历史用例留下过一堆文件
        // （这条一开始就是那么写的，结果收集到几百个文件、红得毫无信息量）。
        int filesBefore = objectFilesOf("md").size();

        TestHttp.Resp r = http.postJson("/api/doc/upload/" + uploadId + "/complete",
                "{\"fileMd5\":\"00000000000000000000000000000000\"}", zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("MD5");
        // **分片必须还在**：这是这个功能存在的意义 —— 不能因为一片坏了就让人重传 50MB
        assertThat(STAGING.resolve(uploadId).resolve("parts").resolve("3.part")).exists();
        // 也不该留下半份对象文件（合并出来的那份必须被删掉）
        assertThat(objectFilesOf("md")).hasSize(filesBefore);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_doc WHERE title LIKE 'MPTEST%'", Integer.class)).isZero();
    }

    @Test
    @DisplayName("complete：请求里的 fileMd5 与 init 登记的不一致 → 400 / 10001（提前拒，不白合并一次）")
    void completeRejectsMd5ThatDisagreesWithInit() throws Exception {
        String uploadId = init(zhangsan);
        for (int part = 1; part <= CHUNK_TOTAL; part++) {
            http.putBytes(chunkPath(uploadId, part), zhangsan, partBytes(part));
        }

        TestHttp.Resp r = http.postJson("/api/doc/upload/" + uploadId + "/complete",
                "{\"fileMd5\":\"" + md5Of("other".getBytes(StandardCharsets.UTF_8)) + "\"}", zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("与初始化时登记的不一致");
    }

    @Test
    @DisplayName("complete：同一个 uploadId 再来一次 → 404 / 10004（会话已随成功合并删除）")
    void completeTwiceIsGone() throws Exception {
        String uploadId = init(zhangsan);
        for (int part = 1; part <= CHUNK_TOTAL; part++) {
            http.putBytes(chunkPath(uploadId, part), zhangsan, partBytes(part));
        }
        http.postJson("/api/doc/upload/" + uploadId + "/complete",
                "{\"fileMd5\":\"" + md5Of(CONTENT) + "\"}", zhangsan, Map.of());

        TestHttp.Resp r = http.postJson("/api/doc/upload/" + uploadId + "/complete",
                "{\"fileMd5\":\"" + md5Of(CONTENT) + "\"}", zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    @Test
    @DisplayName("complete：请求体可以省掉 fileMd5（服务端用 init 登记的那个）")
    void completeWithoutBodyWorks() throws Exception {
        String uploadId = init(zhangsan);
        for (int part = 1; part <= CHUNK_TOTAL; part++) {
            http.putBytes(chunkPath(uploadId, part), zhangsan, partBytes(part));
        }

        TestHttp.Resp r = http.postJson("/api/doc/upload/" + uploadId + "/complete",
                "{}", zhangsan, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private String login(String username) throws Exception {
        TestHttp.Resp r = http.postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}",
                Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(r.body());
        assertThat(m.find()).as("登录响应里没有 token：" + r.body()).isTrue();
        return m.group(1);
    }

    private String initJson(long kbId, String md5) {
        return """
                {"kbId":"%d","fileName":"handbook.md","fileSize":%d,"fileMd5":"%s",
                 "chunkSize":%d,"chunkTotal":%d,"title":"%s分片文档","tags":"mp,e2e"}
                """.formatted(kbId, CONTENT.length, md5, CHUNK_SIZE, CHUNK_TOTAL, TITLE_PREFIX);
    }

    private String init(String token) throws Exception {
        return init(token, md5Of(CONTENT));
    }

    private String init(String token, String md5) throws Exception {
        TestHttp.Resp r = http.postJson("/api/doc/upload/init", initJson(KB_OWNED, md5), token, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return uploadIdOf(r);
    }

    private static String uploadIdOf(TestHttp.Resp r) {
        Matcher m = UPLOAD_ID.matcher(r.body());
        assertThat(m.find()).as("响应里没有 uploadId：" + r.body()).isTrue();
        return m.group(1);
    }

    private static long docIdOf(TestHttp.Resp r) {
        Matcher m = DOC_ID.matcher(r.body());
        assertThat(m.find()).as("响应里没有 docId：" + r.body()).isTrue();
        return Long.parseLong(m.group(1));
    }

    private static String chunkPath(String uploadId, int partNumber) {
        return "/api/doc/upload/" + uploadId + "/chunk?partNumber=" + partNumber;
    }

    /** 第 {@code part} 片的内容（1-based） */
    private static byte[] partBytes(int part) {
        int from = (part - 1) * CHUNK_SIZE;
        byte[] out = new byte[CHUNK_SIZE];
        System.arraycopy(CONTENT, from, out, 0, CHUNK_SIZE);
        return out;
    }

    private static String md5Of(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(content));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 存储根下所有该类型的对象文件（用来断言"失败时没留下半份"） */
    private static java.util.List<Path> objectFilesOf(String fileType) throws IOException {
        if (!Files.isDirectory(STORAGE)) {
            return java.util.List.of();
        }
        try (Stream<Path> walk = Files.walk(STORAGE)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith("." + fileType))
                    .toList();
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 测试清理失败不该掩盖断言结果
                }
            });
        }
    }
}
