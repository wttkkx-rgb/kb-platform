package com.itwangkai.kb.modules.doc;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.AiPurgeNotifier;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.StorageProperties;
import com.itwangkai.kb.infra.storage.LocalDiskStorage;
import com.itwangkai.kb.infra.storage.UploadStaging;
import com.itwangkai.kb.modules.doc.dto.DocUploadForm;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
import com.itwangkai.kb.modules.doc.service.impl.DocServiceImpl;
import com.itwangkai.kb.modules.doc.support.IngestRequestFactory;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import com.itwangkai.kb.modules.kb.service.KbService;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import com.itwangkai.kb.modules.user.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code upload} 里<b>HTTP 测试打不到的那几条分支</b> —— 尤其是业务层的大小闸门。
 *
 * <p><b>为什么业务层大小闸门要用单测而不是 HTTP 测试</b>：容器层那条
 * （{@code MaxUploadSizeExceededException}）是 Tomcat 在请求体还没读完时就抛的，
 * 而它有一个"吞掉剩余请求体"的窗口（{@code maxSwallowSize}），超过那个窗口后
 * Tomcat 会<b>直接断开连接</b> —— 客户端拿到的不是我们的 30002 JSON，而是一个
 * {@code IOException}。也就是说"传一个超大文件看返回 30002"这条断言，
 * 在 HTTP 测试里根本测不出来（要么测到的是容器层、要么是连接被断）。
 *
 * <p>业务层那条闸门（{@code LocalDiskStorage#save} 里 {@code size > maxFileSize}）的成立
 * 条件与容器层完全无关 —— 它只依赖"声明的大小超过配置上限"这个事实，
 * 用一个小上限 + 一个声称超大文件的桩，就能在不起容器的情况下钉死它。
 * 这正是这条闸门存在的意义：<b>即使容器层哪天被绕过去（换成对象存储直传），
 * 这一层仍然拦得住</b>。
 *
 * <p>这里用<b>真</b>的 {@link LocalDiskStorage} 而不是 mock：要验的就是
 * "声明 10 字节、上限 1 字节 → 抛 30002，且不写盘"这个真实行为。mock 掉存储等于
 * 把要测的那一层换成替身（{@code LESSONS} 第 27 条）。
 */
class DocUploadLimitTest {

    private static final long KB_ID = 9002L;
    private static final long USER_ID = 2L;

    private KbDocMapper kbDocMapper;
    private KbPermissionService permissionService;
    private KbService kbService;
    private AiClient aiClient;
    private DocServiceImpl service;
    private Path storageRoot;

    @BeforeEach
    void setUp() throws Exception {
        kbDocMapper = mock(KbDocMapper.class);
        permissionService = mock(KbPermissionService.class);
        kbService = mock(KbService.class);
        aiClient = mock(AiClient.class);

        // 真存储 + 1 字节上限：把"超过上限"这个条件压到极小，别的用例不用传真实大文件
        StorageProperties props = new StorageProperties();
        props.setRoot("./target/test-storage-limit");
        props.setMaxFileSize(DataSize.ofBytes(1));
        LocalDiskStorage storage = new LocalDiskStorage(props);
        storageRoot = props.rootPath();

        service = new DocServiceImpl(
                kbDocMapper, permissionService, mock(UserService.class),
                kbService, storage, aiClient, mock(AiPurgeNotifier.class), props,
                mock(UploadStaging.class), new ObjectMapper(), new IngestRequestFactory(storage));

        // 让"校验到大小"之前的所有步骤都通过：登录态 + 有部门的用户 + 可见的库
        UserContext.set(new LoginUser(USER_ID, "zhangsan", "张三", 1001L, List.of("USER")));
        when(kbService.detail(KB_ID)).thenReturn(detailOf(KB_ID));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
        deleteQuietly(storageRoot);
    }

    @Test
    @DisplayName("声明大小超过业务层上限 → 30002，且**不落库、不写盘、不投递**")
    void oversizedFileIsRejectedAtBusinessLayer() {
        // 声明 8 字节，但上限只有 1 字节 —— 走"写盘之前"的那道闸门
        DocUploadForm form = new DocUploadForm(
                String.valueOf(KB_ID), multipartOf("big.txt", 8, "x".repeat(8).getBytes()),
                "超大", null, null, false);

        assertThatThrownBy(() -> service.upload(form))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_TOO_LARGE);

        verify(kbDocMapper, never()).insert(any(com.itwangkai.kb.modules.doc.entity.KbDoc.class));
        verify(aiClient, never()).ingest(any());
        assertThat(storageRoot).as("被拒绝的上传不该写盘").doesNotExist();
    }

    @Test
    @DisplayName("声明 0 字节但实际有内容 → 存储层的「字节数与声明不符」兜成 50001，不是静默落个半截文件")
    void sizeMismatchIsStorageError() {
        // 声明 0（multipart 的 getSize 理论上不会这样，但桩可以，用来验存储层的兜底）
        DocUploadForm form = new DocUploadForm(
                String.valueOf(KB_ID), multipartOf("liar.txt", 0, "abcdef".getBytes()),
                "谎报", null, null, false);

        // 业务层闸门放行（0 没超 1 字节上限），但存储层会拒绝"声明 0 却读到了 6 字节"
        assertThatThrownBy(() -> service.upload(form))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.STORAGE_ERROR);

        verify(kbDocMapper, never()).insert(any(com.itwangkai.kb.modules.doc.entity.KbDoc.class));
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static KbDetailVO detailOf(long kbId) {
        return new KbDetailVO(String.valueOf(kbId), "研发内部库", "rd", "desc",
                "PRIVATE", 500, 75, null, String.valueOf(USER_ID), "张三",
                0L, 0L, 0L, "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z");
    }

    /** 一个只认 {@code getOriginalFilename / getSize / getInputStream} 的最小 MultipartFile 桩 */
    private static MultipartFile multipartOf(String name, long size, byte[] content) {
        return new MultipartFile() {
            @Override public String getName() { return "file"; }
            @Override public String getOriginalFilename() { return name; }
            @Override public String getContentType() { return "application/octet-stream"; }
            @Override public boolean isEmpty() { return content.length == 0; }
            @Override public long getSize() { return size; }
            @Override public byte[] getBytes() { return content; }
            @Override public InputStream getInputStream() { return new ByteArrayInputStream(content); }
            @Override public void transferTo(java.io.File dest) throws IOException, IllegalStateException {
                Files.copy(new ByteArrayInputStream(content), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        };
    }

    private static void deleteQuietly(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            paths.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 测试清理，尽力而为
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }
}
