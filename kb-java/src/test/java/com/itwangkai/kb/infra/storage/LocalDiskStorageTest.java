package com.itwangkai.kb.infra.storage;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.StorageProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link LocalDiskStorage} 的单元测试。
 *
 * <p><b>为什么这个类必须有自己的一份测试</b>：它的 {@code resolve()} 是整套上传/下载链路里
 * <b>唯一的安全边界</b> —— 挡的是"key 把路径穿出存储根目录"，而 key 的来源是数据库里那一列
 * {@code kb_doc.oss_key}（今天由上传接口用 UUID 写，明天可能来自数据迁移或人工改库）。
 * 少了这道检查，一个值为 {@code ../../application-local.yml} 的 key 就能让下载接口
 * 把数据库密码当"文档"发给任何人。<b>这种边界只有在测试里才看得见</b> —— 界面上一切正常。
 *
 * <p>另外两类断言也很容易漏：<b>写盘失败不留残渣</b>（{@code *.part-*} 文件没有任何入口能看到，
 * 攒起来只能靠手工 du 才发现）、<b>{@code fetchableUrl} 的百分号编码</b>
 * （路径里有空格时，自己拼 {@code "file://" + path} 得到的地址在 kb-ai 的 urlparse
 * 那里会被截断成半截路径，症状是"文件不存在"而 Java 这边明明有）。
 */
class LocalDiskStorageTest {

    @TempDir
    Path tempDir;

    private static final byte[] PAYLOAD = "员工每年五天带薪年假。".getBytes(StandardCharsets.UTF_8);

    private LocalDiskStorage storage() {
        return storage(1024);
    }

    private LocalDiskStorage storage(long maxBytes) {
        StorageProperties props = new StorageProperties();
        props.setRoot(tempDir.resolve("root").toString());
        props.setMaxFileSize(DataSize.ofBytes(maxBytes));
        return new LocalDiskStorage(props);
    }

    private static InputStream bytes(byte[] content) {
        return new ByteArrayInputStream(content);
    }

    // ==================================================================
    // 一、正常往返
    // ==================================================================

    @Test
    @DisplayName("save → size → open 逐字节一致；fetchableUrl 是 file:// 且指向真实文件")
    void roundTrip() throws IOException {
        LocalDiskStorage storage = storage();

        storage.save("2026/10/handbook.md", bytes(PAYLOAD), PAYLOAD.length);

        assertThat(storage.size("2026/10/handbook.md")).isEqualTo(PAYLOAD.length);
        try (InputStream in = storage.open("2026/10/handbook.md")) {
            assertThat(in.readAllBytes()).isEqualTo(PAYLOAD);
        }

        String url = storage.fetchableUrl("2026/10/handbook.md");
        assertThat(url).as("kb-ai 的 _materialize() 只认 file:// 这一种本机形态")
                .startsWith("file:");
        assertThat(Files.readAllBytes(Path.of(URI.create(url)))).isEqualTo(PAYLOAD);
    }

    @Test
    @DisplayName("★ 路径里有空格时 fetchableUrl 做百分号编码（自己拼 file:// 会在 urlparse 处被截断）")
    void fetchableUrlEncodesSpaces() throws IOException {
        LocalDiskStorage storage = storage();
        storage.save("2026/10/a b.md", bytes(PAYLOAD), PAYLOAD.length);

        String url = storage.fetchableUrl("2026/10/a b.md");

        assertThat(url).as("空格必须编码成 %20，否则下游拿到的是半截路径").contains("%20");
        assertThat(url).doesNotContain(" ");
        assertThat(Files.readAllBytes(Path.of(URI.create(url)))).isEqualTo(PAYLOAD);
    }

    // ==================================================================
    // 二、安全边界：key 越界
    // ==================================================================

    @Test
    @DisplayName("★ 路径穿越被拒：../../x 穿不出存储根目录，且报 50001 不是 10001")
    void parentTraversalIsRejected() {
        LocalDiskStorage storage = storage();

        assertThatThrownBy(() -> storage.save("../../escape.md", bytes(PAYLOAD), PAYLOAD.length))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .as("这是服务端 bug / 脏数据，不是用户参数错 —— 必须是 50001")
                .isEqualTo(ResultCode.STORAGE_ERROR);

        assertThat(tempDir.resolve("escape.md")).as("一个字节都不许落到根目录外面").doesNotExist();
    }

    @Test
    @DisplayName("★ 绝对路径风格的 key 也被拒（/etc/passwd、C:/Windows/... 之类）")
    void absoluteKeyIsRejected() {
        LocalDiskStorage storage = storage();

        assertThatThrownBy(() -> storage.open("/etc/passwd"))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> storage.open("C:/Windows/win.ini"))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("★ 空 key / '.' 被拒：'.' 解析出来正好是根目录本身，startsWith 对它返回 true")
    void blankAndRootKeysAreRejected() {
        LocalDiskStorage storage = storage();

        for (String key : new String[]{null, "", "   ", ".", "./", "a/.."}) {
            assertThatThrownBy(() -> storage.size(key))
                    .as("key=%s 必须被拒 —— 否则 delete 会去删整个存储根目录", key)
                    .isInstanceOf(BizException.class);
        }
    }

    // ==================================================================
    // 三、失败不留残渣
    // ==================================================================

    @Test
    @DisplayName("声明的长度比实际内容长 → 立刻中断，目标文件与临时文件都不留")
    void shorterThanDeclaredLeavesNothing() throws IOException {
        LocalDiskStorage storage = storage();

        assertThatThrownBy(() -> storage.save("2026/10/short.md", bytes(PAYLOAD), PAYLOAD.length + 1))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.STORAGE_ERROR);

        assertThat(findPartFiles()).as("*.part-* 没有任何入口能看到，必须当场清掉").isEmpty();
        assertThat(tempDir.resolve("root/2026/10/short.md")).doesNotExist();
    }

    @Test
    @DisplayName("实际内容比声明的更长 → 中断，不把磁盘写到满")
    void longerThanDeclaredIsRejected() throws IOException {
        LocalDiskStorage storage = storage();

        assertThatThrownBy(() -> storage.save("2026/10/long.md", bytes(PAYLOAD), 4))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.STORAGE_ERROR);

        assertThat(findPartFiles()).isEmpty();
        assertThat(tempDir.resolve("root/2026/10/long.md")).doesNotExist();
    }

    @Test
    @DisplayName("超过业务层上限 → 30002（这是用户的文件太大，不是存储坏了）")
    void overBusinessLimitIsTooLarge() {
        LocalDiskStorage storage = storage(4);

        assertThatThrownBy(() -> storage.save("2026/10/big.md", bytes(PAYLOAD), PAYLOAD.length))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_TOO_LARGE);
    }

    // ==================================================================
    // 四、读不到 / 删干净
    // ==================================================================

    @Test
    @DisplayName("文件不存在 → 10004（前端能说文件已丢失，而不是系统繁忙）")
    void missingFileIsNotFound() {
        LocalDiskStorage storage = storage();

        assertThatThrownBy(() -> storage.size("2026/10/none.md"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.NOT_FOUND);
        assertThatThrownBy(() -> storage.fetchableUrl("2026/10/none.md"))
                .as("先确认文件在再给地址 —— 否则'投递了一个指向空文件的地址'要等 Python 那边才炸")
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("delete 幂等：空 key 不报错，删两次也不报错")
    void deleteIsIdempotent() {
        LocalDiskStorage storage = storage();
        storage.save("2026/10/gone.md", bytes(PAYLOAD), PAYLOAD.length);

        storage.delete("2026/10/gone.md");
        assertThat(tempDir.resolve("root/2026/10/gone.md")).doesNotExist();

        storage.delete("2026/10/gone.md");
        storage.delete(null);
        storage.delete("   ");
    }

    /** 找存储根目录下所有临时文件。用 walk 而不是 list：key 带层级 */
    private List<Path> findPartFiles() throws IOException {
        Path root = tempDir.resolve("root");
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(p -> p.getFileName().toString().contains(".part-")).toList();
        }
    }
}
