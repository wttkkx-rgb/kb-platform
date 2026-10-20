package com.itwangkai.kb.infra.storage;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.StorageProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code UploadStaging} 的纯单测（真磁盘，{@link TempDir}）。
 *
 * <p><b>为什么这一层单测比接口层的测试更重要</b>：分片上传的三个接口最终都落到
 * "目录里那几个文件在不在、拼起来是不是原文"上。接口测试能验通一条 happy path，
 * 但验不了"第 2 片被截断"、"会话过期"、"两次并发 complete"这些只有在存储层
 * 才能精确制造的状态。所以这里的用例直接对着文件系统断言。
 *
 * <p><b>不用 Memory 文件系统 / 不 mock {@code Files}</b>：这套实现的价值就是
 * "落盘、重启还在"。mock 掉之后，测的就是一段自己写的 if-else。
 */
@DisplayName("UploadStaging：会话、分片、拼接、过期与互斥")
class UploadStagingTest {

    private static final byte[] CONTENT = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
    /** 16 字节切 4 片，每片 4 字节 */
    private static final int CHUNK_SIZE = 4;
    private static final int CHUNK_TOTAL = 4;

    @TempDir
    Path tempDir;

    private Path stagingRoot;
    private UploadStaging staging;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setRoot(tempDir.resolve("storage").toString());
        stagingRoot = tempDir.resolve("uploads");
        props.setStagingRoot(stagingRoot.toString());
        props.setUploadExpire(Duration.ofHours(24));
        staging = new UploadStaging(props);
    }

    @Test
    @DisplayName("create → read：11 个字段全部原样回来（含 null 的 title/tags/extraMeta）")
    void createThenReadRoundTrips() {
        String uploadId = staging.create(session(null, null, null));

        UploadStaging.Session read = staging.read(uploadId);

        assertThat(uploadId).matches("[0-9a-f-]{36}");
        assertThat(read.kbId()).isEqualTo(9002L);
        assertThat(read.fileName()).isEqualTo("handbook.md");
        assertThat(read.fileSize()).isEqualTo(CONTENT.length);
        assertThat(read.fileMd5()).isEqualTo("0123456789abcdef0123456789abcdef");
        assertThat(read.chunkSize()).isEqualTo(CHUNK_SIZE);
        assertThat(read.chunkTotal()).isEqualTo(CHUNK_TOTAL);
        assertThat(read.deptId()).isEqualTo(1001L);
        assertThat(read.uploadedBy()).isEqualTo(7L);
        // null 写成空串再读回来，必须还原成 null —— 空标题和没传标题是两件事
        assertThat(read.title()).isNull();
        assertThat(read.tags()).isNull();
        assertThat(read.extraMeta()).isNull();
        assertThat(read.createdAt()).isPositive();
    }

    @Test
    @DisplayName("create：中文文件名与带冒号的 extraMeta 也能原样回来（Properties 的转义够用）")
    void createRoundTripsNonAsciiValues() {
        String extraMeta = "{\"作者\":\"张三\",\"k\":1}";
        // 这里手工构造 Session（不用 session() 助手）：要验的正是**中文文件名**能不能原样回来，
        // 而助手里写死了 handbook.md。这个用例抓到过一个真 bug：
        // 写 session 用的是 UTF-8 的 Writer，读却用了 load(InputStream)（ISO-8859-1），
        // 于是文件名变成 "ååçææ¡£" 并一路流进 kb_doc.title。
        UploadStaging.Session session = new UploadStaging.Session(
                9002L, "员工手册.md", CONTENT.length, "0123456789abcdef0123456789abcdef",
                CHUNK_SIZE, CHUNK_TOTAL, 1001L, 7L, "员工手册", "a,b", extraMeta,
                System.currentTimeMillis());
        String uploadId = staging.create(session);

        UploadStaging.Session read = staging.read(uploadId);

        assertThat(read.fileName()).isEqualTo("员工手册.md");
        assertThat(read.title()).isEqualTo("员工手册");
        assertThat(read.extraMeta()).isEqualTo(extraMeta);
    }

    @Test
    @DisplayName("writePart → uploadedParts：升序返回，且第二次写同一片是覆盖不是追加")
    void partsAreListedInOrderAndOverwritable() {
        String uploadId = staging.create(session(null, null, null));

        staging.writePart(uploadId, 3, stream(part(3)), CHUNK_SIZE);
        staging.writePart(uploadId, 1, stream(part(1)), CHUNK_SIZE);
        assertThat(staging.uploadedParts(uploadId)).containsExactly(1, 3);

        staging.writePart(uploadId, 1, stream("XXXX".getBytes(StandardCharsets.UTF_8)), CHUNK_SIZE);

        assertThat(staging.uploadedParts(uploadId)).containsExactly(1, 3);
        assertThat(readPart(uploadId, 1)).isEqualTo("XXXX".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("writePart：字节数与应有的长度不符 → 10001，且**不留半截分片**")
    void shortPartIsRejectedAndNotLeftBehind() {
        String uploadId = staging.create(session(null, null, null));

        assertThatThrownBy(() -> staging.writePart(uploadId, 1, stream("01".getBytes(StandardCharsets.UTF_8)), CHUNK_SIZE))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.PARAM_INVALID);

        // 半截分片会让合并时总长度少 2 字节，最终报成"MD5 不符" —— 必须当场就没了
        assertThat(stagingRoot.resolve(uploadId).resolve("parts").resolve("1.part")).doesNotExist();
        assertThat(staging.uploadedParts(uploadId)).isEmpty();
    }

    @Test
    @DisplayName("missingParts：缺哪几片要说出来（不能只回一句“不全”）")
    void missingPartsListsGaps() {
        String uploadId = staging.create(session(null, null, null));
        staging.writePart(uploadId, 1, stream(part(1)), CHUNK_SIZE);
        staging.writePart(uploadId, 3, stream(part(3)), CHUNK_SIZE);

        assertThat(staging.missingParts(uploadId, CHUNK_TOTAL)).containsExactly(2, 4);
    }

    @Test
    @DisplayName("openAll：按序号拼起来就是原文（顺序错了这里立刻能看出来）")
    void openAllConcatenatesInOrder() throws IOException {
        String uploadId = staging.create(session(null, null, null));
        for (int i = 1; i <= CHUNK_TOTAL; i++) {
            staging.writePart(uploadId, i, stream(part(i)), CHUNK_SIZE);
        }

        try (InputStream all = staging.openAll(uploadId, CHUNK_TOTAL)) {
            assertThat(all.readAllBytes()).isEqualTo(CONTENT);
        }
    }

    @Test
    @DisplayName("openAll：缺片 → 10001（在写任何字节之前就失败）")
    void openAllFailsOnMissingPart() {
        String uploadId = staging.create(session(null, null, null));
        staging.writePart(uploadId, 1, stream(part(1)), CHUNK_SIZE);

        assertThatThrownBy(() -> staging.openAll(uploadId, CHUNK_TOTAL))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("缺少分片：2");
    }

    @Test
    @DisplayName("lockComplete：第二次抢锁 → 30003（两次并发合并会落两条文档）")
    void lockCompleteIsExclusive() {
        String uploadId = staging.create(session(null, null, null));

        staging.lockComplete(uploadId);

        assertThatThrownBy(() -> staging.lockComplete(uploadId))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_STATUS_ILLEGAL);
    }

    @Test
    @DisplayName("lockComplete → unlockComplete → 能再抢（失败路径要能重试）")
    void lockCanBeReleased() {
        String uploadId = staging.create(session(null, null, null));
        staging.lockComplete(uploadId);
        staging.unlockComplete(uploadId);

        staging.lockComplete(uploadId);

        assertThat(stagingRoot.resolve(uploadId).resolve("completing")).exists();
    }

    @Test
    @DisplayName("discard → 目录整个消失，再 read 就是 10004")
    void discardRemovesEverything() {
        String uploadId = staging.create(session(null, null, null));
        staging.writePart(uploadId, 1, stream(part(1)), CHUNK_SIZE);

        staging.discard(uploadId);

        assertThat(stagingRoot.resolve(uploadId)).doesNotExist();
        assertThatThrownBy(() -> staging.read(uploadId))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.NOT_FOUND);
    }

    @Test
    @DisplayName("read：uploadId 不是 UUID 形态 → 10004（路径参数不能直接当路径用）")
    void invalidUploadIdIsNotFound() {
        for (String bad : List.of("../../etc/passwd", "..", "", "not-a-uuid")) {
            assertThatThrownBy(() -> staging.read(bad))
                    .as("uploadId = " + bad)
                    .isInstanceOf(BizException.class)
                    .extracting(e -> ((BizException) e).getResultCode())
                    .isEqualTo(ResultCode.NOT_FOUND);
        }
    }

    @Test
    @DisplayName("★ 过期会话：read 直接 10004，并把那个目录清掉（不留孤儿）")
    void expiredSessionIsRejectedAndPurged() throws IOException {
        String uploadId = staging.create(session(null, null, null));
        Path dir = stagingRoot.resolve(uploadId);
        // 把 mtime 拨到 25 小时前：过期判定按"最后一次写入"，不看 createdAt
        FileTime old = FileTime.from(Instant.now().minus(Duration.ofHours(25)));
        Files.setLastModifiedTime(dir.resolve("session.properties"), old);
        Files.setLastModifiedTime(dir.resolve("parts"), old);
        Files.setLastModifiedTime(dir, old);

        assertThatThrownBy(() -> staging.read(uploadId))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已过期");

        assertThat(dir).doesNotExist();
    }

    @Test
    @DisplayName("purgeExpired：只清过期的，新鲜的不动")
    void purgeExpiredKeepsFreshSessions() throws IOException {
        String fresh = staging.create(session(null, null, null));
        String stale = staging.create(session(null, null, null));
        Path staleDir = stagingRoot.resolve(stale);
        FileTime old = FileTime.from(Instant.now().minus(Duration.ofHours(25)));
        Files.setLastModifiedTime(staleDir.resolve("session.properties"), old);
        Files.setLastModifiedTime(staleDir.resolve("parts"), old);
        Files.setLastModifiedTime(staleDir, old);

        int purged = staging.purgeExpired();

        assertThat(purged).isEqualTo(1);
        assertThat(staleDir).doesNotExist();
        assertThat(stagingRoot.resolve(fresh)).exists();
    }

    @Test
    @DisplayName("构造期校验：staging-root 与 root 相同 → 启动失败（临时分片不能和业务对象混一起）")
    void sameRootAndStagingIsRejected() {
        StorageProperties props = new StorageProperties();
        props.setRoot(tempDir.resolve("same").toString());
        props.setStagingRoot(tempDir.resolve("same").toString());

        assertThatThrownBy(props::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不能与 kb.storage.root 相同");
    }

    @Test
    @DisplayName("构造期校验：upload-expire 为 0 → 启动失败（0 会被理解成“立刻过期”）")
    void zeroExpireIsRejected() {
        StorageProperties props = new StorageProperties();
        props.setRoot(tempDir.resolve("a").toString());
        props.setStagingRoot(tempDir.resolve("b").toString());
        props.setUploadExpire(Duration.ZERO);

        assertThatThrownBy(props::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("upload-expire");
    }

    // ------------------------------------------------------------------

    private UploadStaging.Session session(String title, String tags, String extraMeta) {
        return new UploadStaging.Session(9002L, "handbook.md", CONTENT.length,
                "0123456789abcdef0123456789abcdef", CHUNK_SIZE, CHUNK_TOTAL,
                1001L, 7L, title, tags, extraMeta, System.currentTimeMillis());
    }

    private static InputStream stream(byte[] bytes) {
        return new ByteArrayInputStream(bytes);
    }

    /** 第 {@code part} 片的内容（1-based） */
    private static byte[] part(int part) {
        byte[] out = new byte[CHUNK_SIZE];
        System.arraycopy(CONTENT, (part - 1) * CHUNK_SIZE, out, 0, CHUNK_SIZE);
        return out;
    }

    private byte[] readPart(String uploadId, int part) {
        try {
            return Files.readAllBytes(stagingRoot.resolve(uploadId).resolve("parts").resolve(part + ".part"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
