package com.itwangkai.kb.modules.doc;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.AiPurgeNotifier;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.StorageProperties;
import com.itwangkai.kb.infra.storage.StorageService;
import com.itwangkai.kb.modules.doc.dto.DocStatusRow;
import com.itwangkai.kb.modules.doc.dto.ReindexVO;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
import com.itwangkai.kb.modules.doc.service.impl.DocServiceImpl;
import com.itwangkai.kb.modules.kb.service.KbService;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import com.itwangkai.kb.modules.user.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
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

    private KbDocMapper kbDocMapper;
    private KbPermissionService permissionService;
    private AiPurgeNotifier aiPurgeNotifier;
    private DocServiceImpl service;

    @BeforeEach
    void setUp() {
        kbDocMapper = mock(KbDocMapper.class);
        permissionService = mock(KbPermissionService.class);
        aiPurgeNotifier = mock(AiPurgeNotifier.class);
        // 上传/下载那半依赖的 Bean 在本类里用不到（本类只覆盖 reindex 的并发分支），
        // 但构造器要求它们 —— 用 mock 而不是删掉参数，是因为这些依赖是 DocServiceImpl
        // 真实需要的，测试不该改变生产类的形状。
        // ObjectMapper 给真对象而不是 mock：extraMeta 的校验依赖它的真实行为，
        // mock 出来的 readTree 永远返回 null，会把"非法 JSON"静默放过。
        service = new DocServiceImpl(
                kbDocMapper,
                permissionService,
                mock(UserService.class),
                mock(KbService.class),
                mock(StorageService.class),
                mock(AiClient.class),
                // 删文档时清 kb-ai 切片。给 mock 是为了"提交后清理"不会被真跑出去打网络，
                // 但要能 verify 它是不是被按对参数调了（见 deleteTellsAiToPurge）。
                aiPurgeNotifier,
                new StorageProperties(),
                new ObjectMapper());
        UserContext.set(new LoginUser(2L, "zhangsan", "张三", 1001L, List.of("USER")));
    }

    @AfterEach
    void tearDown() {
        // 线程级上下文，不清理会跟着这个线程走到下一个测试类
        UserContext.clear();
    }

    // ==================================================================
    // 重建索引：条件更新落空
    // ==================================================================

    @Test
    @DisplayName("★ 条件更新落空（读出来与写回去之间状态被改走）→ 30003，且绝不去删切片")
    void reindexFailsWhenOptimisticLockMisses() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        // 桩规定的就是"UPDATE ... WHERE status='READY' AND index_version=1 命中 0 行"
        when(kbDocMapper.resetForReindex(anyLong(), anyString(), any(), anyInt(), anyString()))
                .thenReturn(0);

        assertThatThrownBy(() -> service.reindex(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_STATUS_ILLEGAL);

        verify(kbDocMapper, never()).deleteSegmentsByDocId(anyLong());
    }

    @Test
    @DisplayName("条件更新命中 → 版本 +1、状态 PENDING、清掉旧切片；参数按约定传给 Mapper")
    void reindexSucceedsWhenOptimisticLockHits() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("READY", 1));
        when(kbDocMapper.resetForReindex(eq(DOC_ID), eq("READY"), eq(1), eq(2), eq("PENDING")))
                .thenReturn(1);
        when(kbDocMapper.deleteSegmentsByDocId(DOC_ID)).thenReturn(2);

        ReindexVO vo = service.reindex(DOC_ID);

        assertThat(vo.docId()).isEqualTo(String.valueOf(DOC_ID));
        assertThat(vo.status()).as("目标状态必须来自 DocStatus 枚举，SQL 里不再抄一份字面量")
                .isEqualTo("PENDING");
        assertThat(vo.indexVersion()).isEqualTo(2);
        verify(kbDocMapper).deleteSegmentsByDocId(DOC_ID);
    }

    @Test
    @DisplayName("index_version 为 null 时按 DDL 默认值 1 起算 → 新版本 2")
    void reindexTreatsNullVersionAsOne() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("FAILED", null));
        when(kbDocMapper.resetForReindex(eq(DOC_ID), eq("FAILED"), eq(null), eq(2), eq("PENDING")))
                .thenReturn(1);

        assertThat(service.reindex(DOC_ID).indexVersion()).isEqualTo(2);
    }

    // ==================================================================
    // 非终态守卫
    // ==================================================================

    @Test
    @DisplayName("非终态（PENDING）不允许删除 → 30003，切片与主表都没动")
    void deleteRefusesNonTerminal() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("PENDING", 1));

        assertThatThrownBy(() -> service.delete(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_STATUS_ILLEGAL);

        verify(kbDocMapper, never()).deleteSegmentsByDocId(anyLong());
    }

    @Test
    @DisplayName("EMBEDDING 也属于'忙'—— 只拦 PARSING 的话，向量还在写、切片元数据已被清掉")
    void deleteRefusesEmbeddingToo() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("EMBEDDING", 1));

        assertThatThrownBy(() -> service.delete(DOC_ID)).isInstanceOf(BizException.class);
        verify(kbDocMapper, never()).deleteSegmentsByDocId(anyLong());
    }

    @Test
    @DisplayName("库里的状态是脏值（认不出的字符串）→ 一律拒绝，往收紧的方向走")
    void deleteRefusesUnknownStatus() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("BROKEN", 1));

        assertThatThrownBy(() -> service.delete(DOC_ID))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.DOC_STATUS_ILLEGAL);

        verify(kbDocMapper, never()).deleteSegmentsByDocId(anyLong());
    }

    @Test
    @DisplayName("终态（FAILED）可以删：先物理删切片、再逻辑删主表，且确实走了 WRITE 闸门")
    void deleteWorksOnTerminal() {
        when(kbDocMapper.selectStatusById(DOC_ID)).thenReturn(row("FAILED", 1));
        when(kbDocMapper.deleteSegmentsByDocId(DOC_ID)).thenReturn(1);

        service.delete(DOC_ID);

        verify(permissionService).requireWrite(any(LoginUser.class), eq(KB_ID));
        verify(kbDocMapper).deleteSegmentsByDocId(DOC_ID);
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
