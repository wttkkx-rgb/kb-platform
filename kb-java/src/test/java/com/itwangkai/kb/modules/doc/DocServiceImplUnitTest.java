package com.itwangkai.kb.modules.doc;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.AiPurgeNotifier;
import com.itwangkai.kb.ai.dto.AiIngestReq;
import com.itwangkai.kb.ai.dto.AiIngestResp;
import com.itwangkai.kb.ai.dto.AiSegment;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.StorageProperties;
import com.itwangkai.kb.infra.storage.StorageService;
import com.itwangkai.kb.infra.storage.UploadStaging;
import com.itwangkai.kb.modules.doc.dto.DocStatusRow;
import com.itwangkai.kb.modules.doc.dto.ReindexVO;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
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
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code DocServiceImpl} 里<b>HTTP 测试打不到的那几条分支</b>。
 *
 * <p>为什么单独开一个不起容器的类：{@code DocApiWebTest} 走真容器 + 真 HTTP，
 * 覆盖的是"请求进来之后会发生什么"；但有几条分支的成立条件是一次
 * <b>读出来与写回去之间的并发改动</b>，HTTP 测试没法插进那个窗口。
 * 唯一的办法是把 Mapper 换成桩，直接规定"条件更新返回 0 行"，然后断言 Service 的反应。
 *
 * <p>它<b>不替代</b> {@code DocApiWebTest}：这里连 SQL 都没跑，断的只是 Java 侧的分支选择。
 * 两边加起来才是"这条规则真的成立"。
 *
 * <p>用 {@code UserContext.set()} 而不是 {@code SecurityContextHolder} 造登录态 ——
 * Service 只认前者，为它拉一个安全上下文是给自己找麻烦。
 */
class DocServiceImplUnitTest {

    private static final long DOC_ID = 9820L;
    private static final long KB_ID = 9002L;
    private static final String OSS_KEY = "kb-demo/rd-spec.pdf";
    private static final String FILE_URL = "file:///tmp/kb-demo/rd-spec.pdf";

    private KbDocMapper kbDocMapper;
    private KbPermissionService permissionService;
    private AiPurgeNotifier aiPurgeNotifier;
    private KbService kbService;
    private StorageService storageService;
    private AiClient aiClient;
    private DocServiceImpl service;

    @BeforeEach
    void setUp() {
        kbDocMapper = mock(KbDocMapper.class);
        permissionService = mock(KbPermissionService.class);
        aiPurgeNotifier = mock(AiPurgeNotifier.class);
        // 这三个原本就地 mock 掉了，2026-10-19 提成字段：reindex 现在真的会投递
        // /ai/ingest，断言"投递出去的请求体对不对"必须能拿到它（见 reindexSends...）。
        kbService = mock(KbService.class);
        storageService = mock(StorageService.class);
        aiClient = mock(AiClient.class);
        // 上传/下载那半依赖的 Bean 在多数用例里用不到，但构造器要求它们 —— 用 mock 而不是
        // 删掉参数，是因为这些依赖是 DocServiceImpl 真实需要的，测试不该改变生产类的形状。
        // ObjectMapper 给真对象而不是 mock：extraMeta 的校验依赖它的真实行为，
        // mock 出来的 readTree 永远返回 null，会把"非法 JSON"静默放过。
        service = new DocServiceImpl(
                kbDocMapper,
                permissionService,
                mock(UserService.class),
                kbService,
                storageService,
                aiClient,
                // 删文档时清 kb-ai 切片。给 mock 是为了"提交后清理"不会被真跑出去打网络，
                // 但要能 verify 它是不是被按对参数调了（见 deleteTellsAiToPurge）。
                aiPurgeNotifier,
                new StorageProperties(),
                // 分片上传的暂存区。这个类的用例都不走分片那条路，
                // 给 mock 是为了不在模块目录下真建一个 ./.data/uploads
                mock(UploadStaging.class),
                new ObjectMapper(), new IngestRequestFactory(storageService));
        UserContext.set(new LoginUser(2L, "zhangsan", "张三", 1001L, List.of("USER")));
        // buildIngestReq 会把"当前用户可见的部门"填进 aclDeptIds。不 stub 的话它返回 null，
        // toStrings(null) 直接 NPE —— 这是 mock 才有的坑，真实现永远返回非 null 列表。
        when(permissionService.accessibleDeptIds(any(LoginUser.class))).thenReturn(List.of(1001L));
    }

    @AfterEach
    void tearDown() {
        // 线程级上下文，不清理会跟着这个线程走到下一个测试类
        UserContext.clear();
    }

    // ==================================================================
    // 重建索引：前提校验 → 条件更新 → 投递 → 失败补偿
    // ==================================================================

    @Test
    @DisplayName("★ 条件更新落空（读出来与写回去之间状态被改走）→ 30003，且绝不投递")
    void reindexFailsWhenOptimisticLockMisses() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        // 桩规定的就是"UPDATE ... WHERE status='READY' AND index_version=1 命中 0 行"
        when(kbDocMapper.resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString()))
                .thenReturn(0);
        // 桩必须给全：不给的话会在 dept_id / oss_key 那道前提校验就被拒，
        // 抛的也是 30003 —— 断言会以**错误的理由**变绿（这类假绿最难发现）。
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(1001L, OSS_KEY));

        assertThatThrownBy(() -> service.reindex(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_STATUS_ILLEGAL);

        // 这两条才是"确实是并发落空"的证据：UPDATE 真的attempted 过，而投递一次都没发生
        verify(kbDocMapper).resetForReindex(eq(DOC_ID), eq("READY"), eq(1), eq(2), eq("PENDING"));
        verify(aiClient, never()).ingest(any());
    }

    @Test
    @DisplayName("条件更新命中 → 版本 +1、状态 PENDING，并且**真的把解析任务投递出去**")
    void reindexSucceedsWhenOptimisticLockHits() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(1001L, OSS_KEY));
        when(kbDocMapper.resetForReindex(eq(DOC_ID), eq("READY"), eq(1), eq(2), eq("PENDING")))
                .thenReturn(1);
        stubIngestHappyPath();

        ReindexVO vo = service.reindex(DOC_ID);

        assertThat(vo.docId()).isEqualTo(String.valueOf(DOC_ID));
        assertThat(vo.status()).as("目标状态必须来自 DocStatus 枚举，SQL 里不再抄一份字面量")
                .isEqualTo("PENDING");
        assertThat(vo.indexVersion()).isEqualTo(2);

        // 【这条断言是 2026-10-19 之前不可能存在的】以前 reindex 根本不调 ingest，
        // 所以"点了重建、文档永远停在 PENDING"没有任何测试能发现。
        AiIngestReq sent = captureIngestReq();
        assertThat(sent.getIndexVersion())
                .as("投递出去的必须是**新**版本：库里已经是 2 了，还发 1 的话 Python 的回调会带 1，"
                        + "被版本判据当旧版本丢掉，文档永远停在 PENDING")
                .isEqualTo(2);
        assertThat(sent.getDocId()).isEqualTo(String.valueOf(DOC_ID));
        assertThat(sent.getFileUrl()).isEqualTo(FILE_URL);
        assertThat(sent.getKbId()).isEqualTo(String.valueOf(KB_ID));
    }

    @Test
    @DisplayName("index_version 为 null 时按 DDL 默认值 1 起算 → 新版本 2")
    void reindexTreatsNullVersionAsOne() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("FAILED", null));
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(1001L, OSS_KEY));
        when(kbDocMapper.resetForReindex(eq(DOC_ID), eq("FAILED"), eq(null), eq(2), eq("PENDING")))
                .thenReturn(1);
        stubIngestHappyPath();

        assertThat(service.reindex(DOC_ID).indexVersion()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 投递用的是**文档自己的**部门，不是点按钮那个人的部门")
    void reindexDispatchesWithDocumentsOwnDeptNotOperators() {
        // 登录用户是技术部（1001，见 setUp），文档归属人力资源部（1002）。
        // 拿操作者顶替的话，技术部的人重建一次就把这份文档挪进了技术部的可见范围 —— 权限错乱。
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(1002L, OSS_KEY));
        when(kbDocMapper.resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString()))
                .thenReturn(1);
        stubIngestHappyPath();

        service.reindex(DOC_ID);

        assertThat(captureIngestReq().getDeptId()).isEqualTo("1002");
    }

    @Test
    @DisplayName("★ 没有部门归属的历史文档 → 拒绝，且**一行数据都没动**（否则会卡在 PENDING 里出不来）")
    void reindexRefusesDocWithoutDeptBeforeTouchingAnything() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("FAILED", 1));
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(null, OSS_KEY));

        assertThatThrownBy(() -> service.reindex(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_STATUS_ILLEGAL);

        // 这条是关键：先把状态推成 PENDING 再拒绝，文档就再也点不了重建了
        // （guardNotBusy 只放行终态），用户只能重新上传。
        verify(kbDocMapper, never()).resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString());
        verify(aiClient, never()).ingest(any());
    }

    @Test
    @DisplayName("没有对象键（上传只完成一半）→ 拒绝，同样不动任何数据")
    void reindexRefusesDocWithoutOssKey() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("FAILED", 1));
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(1001L, null));

        assertThatThrownBy(() -> service.reindex(DOC_ID)).isInstanceOf(BizException.class);

        verify(kbDocMapper, never()).resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString());
    }

    @Test
    @DisplayName("★ 投递失败 → 把文档退回重建之前那一版（否则停在 PENDING，连重试都点不了）")
    void reindexRestoresPreviousVersionWhenDispatchFails() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(1001L, OSS_KEY));
        when(kbDocMapper.resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString()))
                .thenReturn(1);
        when(kbService.detail(KB_ID)).thenReturn(detail());
        when(storageService.fetchableUrl(OSS_KEY)).thenReturn(FILE_URL);
        when(aiClient.ingest(any())).thenThrow(new RuntimeException("连不上 kb-ai"));
        when(kbDocMapper.restoreAfterFailedReindex(
                eq(DOC_ID), eq("PENDING"), eq(2), eq("READY"), eq(1), eq(0), eq(null)))
                .thenReturn(1);

        assertThatThrownBy(() -> service.reindex(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .as("用户看到的必须是'投递失败'，不是'状态非法'——后者会让他去点刷新")
                .isEqualTo(ResultCode.MQ_SEND_FAILED);

        // 退回的是**旧**版本（1）与旧状态（READY），不是刚写进去的 2/PENDING。
        // 退回旧版而不是标 FAILED：投递失败时旧切片在 kb-ai 里还在，标 FAILED 与事实不符。
        verify(kbDocMapper).restoreAfterFailedReindex(
                eq(DOC_ID), eq("PENDING"), eq(2), eq("READY"), eq(1), eq(0), eq(null));
    }

    @Test
    @DisplayName("补偿落空（这行被别人改过）→ 抛的仍是 30002，不把补偿失败误报成用户错误")
    void reindexStillReportsDispatchFailureWhenRestoreMisses() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(1001L, OSS_KEY));
        when(kbDocMapper.resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString()))
                .thenReturn(1);
        when(kbService.detail(KB_ID)).thenReturn(detail());
        when(storageService.fetchableUrl(OSS_KEY)).thenReturn(FILE_URL);
        when(aiClient.ingest(any())).thenThrow(new RuntimeException("连不上 kb-ai"));
        // 补偿命中 0 行 = 补偿没生效，此时只能打 ERROR 交给人看
        when(kbDocMapper.restoreAfterFailedReindex(
                anyLong(), anyString(), any(), anyString(), any(), any(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.reindex(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.MQ_SEND_FAILED);
    }

    @Test
    @DisplayName("投递响应超时保留新版本，恢复轮询可以安全重投")
    void reindexKeepsNewVersionWhenDispatchAcknowledgementIsLost() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        when(kbDocMapper.selectById(DOC_ID)).thenReturn(doc(1001L, OSS_KEY));
        when(kbDocMapper.resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString())).thenReturn(1);
        when(kbService.detail(KB_ID)).thenReturn(detail());
        when(storageService.fetchableUrl(OSS_KEY)).thenReturn(FILE_URL);
        when(aiClient.ingest(any())).thenThrow(new BizException(ResultCode.AI_TIMEOUT));

        assertThatCode(() -> service.reindex(DOC_ID)).doesNotThrowAnyException();
        verify(kbDocMapper).resetForReindex(DOC_ID, "READY", 1, 2, "PENDING");
        verify(kbDocMapper, never()).restoreAfterFailedReindex(
                anyLong(), anyString(), any(), anyString(), any(), any(), any());
    }

    // ==================================================================
    // 非终态守卫
    // ==================================================================

    @Test
    @DisplayName("非终态（PENDING）不允许删除 → 30003，主表与 kb-ai 切片都没动")
    void deleteRefusesNonTerminal() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("PENDING", 1));

        assertThatThrownBy(() -> service.delete(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_STATUS_ILLEGAL);

        verify(kbDocMapper, never()).deleteById(anyLong());
        verify(aiPurgeNotifier, never()).purgeDocsAfterCommit(anyLong(), any(), anyString());
    }

    @Test
    @DisplayName("EMBEDDING 也属于'忙'—— 只拦 PARSING 的话，向量还在写、切片已经被清掉")
    void deleteRefusesEmbeddingToo() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("EMBEDDING", 1));

        assertThatThrownBy(() -> service.delete(DOC_ID)).isInstanceOf(BizException.class);
        verify(kbDocMapper, never()).deleteById(anyLong());
    }

    @Test
    @DisplayName("库里的状态是脏值（认不出的字符串）→ 一律拒绝，往收紧的方向走")
    void deleteRefusesUnknownStatus() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("BROKEN", 1));

        assertThatThrownBy(() -> service.delete(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_STATUS_ILLEGAL);

        verify(kbDocMapper, never()).deleteById(anyLong());
    }

    @Test
    @DisplayName("终态（FAILED）可以删：逻辑删主表，且确实走了 WRITE 闸门")
    void deleteWorksOnTerminal() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("FAILED", 1));

        service.delete(DOC_ID);

        verify(permissionService).requireWrite(any(LoginUser.class), eq(KB_ID));
        verify(kbDocMapper).deleteById(DOC_ID);
    }

    @Test
    @DisplayName("★ 删文档要把 (kbId, [docId]) 交给 kb-ai 清理 —— 不能是空集合、也不能是别的库")
    void deleteTellsAiToPurgeTheRightDoc() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));

        service.delete(DOC_ID);

        // 三个参数都得对：
        //  - kbId：kb-ai 侧是"按库 + 按文档"双条件收窄，库传错就一行都删不到（静默）；
        //  - docIds：**空集合在 kb-ai 侧等于"什么都不删"**，传错了删文档就变成静默无效；
        //  - 而且要是单元素列表，不是整个库（那是删库那条路的参数形态）。
        verify(aiPurgeNotifier).purgeDocsAfterCommit(eq(KB_ID), eq(List.of(DOC_ID)), anyString());
    }

    @Test
    @DisplayName("被拒绝的删除（非终态）不该触发 kb-ai 清理 —— 文档还在，切片不能少")
    void refusedDeleteDoesNotPurgeAi() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("PENDING", 1));

        assertThatThrownBy(() -> service.delete(DOC_ID)).isInstanceOf(BizException.class);

        verify(aiPurgeNotifier, never()).purgeDocsAfterCommit(anyLong(), any(), anyString());
    }

    /** 投递成功这一条公共桩：kb 配置、取文件地址、kb-ai 受理 */
    private void stubIngestHappyPath() {
        when(kbService.detail(KB_ID)).thenReturn(detail());
        when(storageService.fetchableUrl(OSS_KEY)).thenReturn(FILE_URL);
        AiIngestResp resp = new AiIngestResp();
        resp.setAccepted(true);
        resp.setTaskId("task-1");
        when(aiClient.ingest(any())).thenReturn(resp);
    }

    /** 取回 Service 真正投递出去的那个请求体，用来断言"发出去的东西对不对" */
    private AiIngestReq captureIngestReq() {
        ArgumentCaptor<AiIngestReq> captor = ArgumentCaptor.forClass(AiIngestReq.class);
        verify(aiClient).ingest(captor.capture());
        return captor.getValue();
    }

    /** 知识库详情只要 chunkSize / chunkOverlap 两个字段，其余给 null（record 允许） */
    private static KbDetailVO detail() {
        return new KbDetailVO(String.valueOf(KB_ID), "研发库", "RD", null, "internal",
                500, 80, null, null, null, 0L, 0L, 0L, null, null);
    }

    private static KbDoc doc(Long deptId, String ossKey) {
        KbDoc d = new KbDoc();
        d.setId(DOC_ID);
        d.setKbId(KB_ID);
        d.setDeptId(deptId);
        d.setOssKey(ossKey);
        d.setFileName("rd-spec.pdf");
        d.setFileType("pdf");
        d.setTitle("研发规范");
        d.setIndexVersion(1);
        return d;
    }

    // ==================================================================
    // 切片原文（§3.5.11）：两道校验
    // ==================================================================

    @Test
    @DisplayName("★ segmentId 不属于这份文档 → 10001，且一次出站请求都不发")
    void segmentRejectsForeignIdBeforeCallingAi() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));

        assertThatThrownBy(() -> service.segment(DOC_ID, "98201-1-0"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .as("必须按 'docId-' 比前缀。按 'docId' 比的话 \"98201-1-0\".startsWith(\"9820\") 是 true，"
                        + "这条会变成放行")
                .isEqualTo(ResultCode.PARAM_INVALID);

        verify(aiClient, never()).segment(anyString());
    }

    @Test
    @DisplayName("kb-ai 回了 200 却没给体 → 10004，不是 NPE（NPE 会变成 99999，把失效报成系统故障）")
    void segmentNullBodyBecomesNotFound() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        when(aiClient.segment(DOC_ID + "-1-0")).thenReturn(null);

        assertThatThrownBy(() -> service.segment(DOC_ID, DOC_ID + "-1-0"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.NOT_FOUND);
    }

    @Test
    @DisplayName("★ kb-ai 回的 docId 与请求的不一致 → 10004（宁可报失效，也不能把别人的正文返回去）")
    void segmentRejectsMismatchedDocIdFromAi() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        AiSegment wrong = new AiSegment();
        wrong.setSegmentId(DOC_ID + "-1-0");
        wrong.setDocId("999999");  // 编得像，但属于另一份文档
        wrong.setContent("别人的正文");
        when(aiClient.segment(DOC_ID + "-1-0")).thenReturn(wrong);

        assertThatThrownBy(() -> service.segment(DOC_ID, DOC_ID + "-1-0"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.NOT_FOUND);
    }

    private static DocStatusRow row(String status, Integer indexVersion) {
        DocStatusRow row = new DocStatusRow();
        row.setId(DOC_ID);
        row.setKbId(KB_ID);
        row.setStatus(status);
        row.setChunkCount(0);
        row.setIndexVersion(indexVersion);
        return row;
    }
}
