package com.itwangkai.kb.modules.kb;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.modules.kb.dto.DocStatusCountRow;
import com.itwangkai.kb.modules.kb.dto.KbStatsQuery;
import com.itwangkai.kb.modules.kb.dto.KbStatsVO;
import com.itwangkai.kb.modules.kb.dto.RetrievalAggRow;
import com.itwangkai.kb.modules.kb.dto.RetrievalTrendRow;
import com.itwangkai.kb.modules.kb.mapper.KbStatsMapper;
import com.itwangkai.kb.modules.kb.service.impl.KbStatsServiceImpl;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code KbStatsServiceImpl} 的纯单元测试（毫秒级，不连库）。
 *
 * <p><b>为什么单独一个类，而不是全塞进 Web 测试</b>：有四件事在真容器里<b>观察不到</b>，
 * 或者观察到的是别的现象：
 * <ol>
 *   <li><b>「什么都没查」这件事。</b> Web 测试只能断言响应是 0，而"返回 0"既可能是
 *       短路了、也可能是查了一圈刚好没数据。只有 {@code verifyNoInteractions}
 *       能证明那个 {@code kb_id IN ()} 的坑真的被绕开了。</li>
 *   <li><b>传给 SQL 的到底是什么时刻。</b> 窗口换算（"结束日期的次日 0 点"）在结果上
 *       看不出来 —— 落在边界上的那行要恰好被包含/排除才会暴露，而夹具很难把
 *       每一种边界都摆出来。用 {@code ArgumentCaptor} 直接看参数最省事。</li>
 *   <li><b>P95 到底取的是第几个。</b> 结果值对不对是必要的，但不够 ——
 *       一个"取最大值"的实现也能在"样本刚好是 10 条"时算出 8000。
 *       这里直接把 offset 抓出来看。</li>
 *   <li><b>「total = 0 时不发那次 P95 查询」。</b> 这是纯粹的执行路径，结果上看不出区别。</li>
 * </ol>
 *
 * <p>夹具与端到端的取值断言在 {@code KbStatsApiWebTest}，两边不重复：
 * 那边验"算出来的数对不对"，这边验"有没有按预想的方式去算"。
 */
@DisplayName("KbStatsServiceImpl：空范围短路、窗口换算、P95 名次")
class KbStatsServiceImplUnitTest {

    private static final long KB_ID = 9002L;

    private KbPermissionService permissionService;
    private KbStatsMapper kbStatsMapper;
    private KbStatsServiceImpl service;

    @BeforeEach
    void setUp() {
        permissionService = mock(KbPermissionService.class);
        kbStatsMapper = mock(KbStatsMapper.class);
        service = new KbStatsServiceImpl(permissionService, kbStatsMapper);
        // 只有 canRead/requireRead 这一对需要真实现（requireRead 是接口上的 default 方法，
        // Mockito 默认会把 default 方法一起打桩成"什么都不做"，那么"无权 → 10003"
        // 这条路径就永远走不到，测试会假绿）。
        doCallRealMethod().when(permissionService).requireRead(any(), any());
        UserContext.set(new LoginUser(2L, "zhangsan", "张三", 1001L, List.of("USER")));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /** 一份"有数据"的默认桩，省得每个用例都写一遍 */
    private void stubHappyPath() {
        DocStatusCountRow doc = new DocStatusCountRow();
        doc.setDocCount(4L);
        doc.setReadyCount(3L);
        when(kbStatsMapper.countDocByStatus(anyList())).thenReturn(doc);

        RetrievalAggRow agg = new RetrievalAggRow();
        agg.setTotal(10L);
        agg.setHitCount(7L);
        agg.setRejectCount(2L);
        agg.setAvgLatency(2860.0);
        when(kbStatsMapper.selectAgg(anyList(), any(), any())).thenReturn(agg);

        when(kbStatsMapper.selectTrend(anyList(), any(), any())).thenReturn(List.of());
        when(kbStatsMapper.selectTopQueries(anyList(), any(), any(), anyInt())).thenReturn(List.of());
        when(kbStatsMapper.selectLatencyAtOffset(anyList(), any(), any(), anyInt())).thenReturn(8000);
    }

    // ==================================================================
    // 一、范围解析
    // ==================================================================

    @Test
    @DisplayName("★ 没有任何可见库 → 返回全 0，且一次库都不查（kb_id IN () 是语法错误）")
    void emptyScopeSkipsEveryQuery() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of());

        KbStatsVO vo = service.stats(query(null, "2026-02-01", "2026-02-07"));

        assertThat(vo.docCoverage()).isZero();
        assertThat(vo.hitRate()).isZero();
        assertThat(vo.rejectRate()).isZero();
        assertThat(vo.avgLatencyMs()).isZero();
        assertThat(vo.p95LatencyMs()).isZero();
        assertThat(vo.topQueries()).isEmpty();
        // 补零照样做：范围是确定的，前端要的就是一条完整的 X 轴
        assertThat(vo.trend()).hasSize(7);
        assertThat(vo.trend()).allSatisfy(p -> {
            assertThat(p.requestCount()).isZero();
            assertThat(p.hitRate()).isZero();
        });

        verifyNoInteractions(kbStatsMapper);
    }

    @Test
    @DisplayName("kbId 传空白串 → 等同于没传，走全部可见库（不能当成'库 ID 是空格'）")
    void blankKbIdFallsBackToAccessibleScope() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        stubHappyPath();

        service.stats(query("   ", "2026-02-01", "2026-02-07"));

        verify(permissionService).accessibleKbIds(any());
        verify(permissionService, never()).requireRead(any(), any());
    }

    @Test
    @DisplayName("只传 to → from 从 to 往前推 6 天（不是'今天往前 6 天'）")
    void fromIsDerivedFromTo() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        stubHappyPath();

        KbStatsVO vo = service.stats(query(null, null, "2026-02-10"));

        // 2026-02-04 00:00:00 <= created_at < 2026-02-11 00:00:00
        ArgumentCaptor<LocalDateTime> from = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> to = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(kbStatsMapper).selectAgg(anyList(), from.capture(), to.capture());

        assertThat(from.getValue()).isEqualTo(LocalDateTime.of(2026, 2, 4, 0, 0));
        assertThat(to.getValue()).isEqualTo(LocalDateTime.of(2026, 2, 11, 0, 0));

        assertThat(vo.trend()).hasSize(7);
        assertThat(vo.trend().get(0).date()).isEqualTo("2026-02-04");
        assertThat(vo.trend().get(6).date()).isEqualTo("2026-02-10");
    }

    @Test
    @DisplayName("from 晚于 to → 10001（不是悄悄返回空）")
    void fromAfterToIsRejected() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));

        assertThatThrownBy(() -> service.stats(query(null, "2026-02-07", "2026-02-01")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("from 不能晚于 to");
        verifyNoInteractions(kbStatsMapper);
    }

    @Test
    @DisplayName("范围超过 366 天 → 10001（不许生成上万点的 trend、也不许让聚合扫全表）")
    void overLongRangeIsRejected() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));

        assertThatThrownBy(() -> service.stats(query(null, "2020-01-01", "2021-01-01")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("时间范围过长");
        verifyNoInteractions(kbStatsMapper);
    }

    @Test
    @DisplayName("日期格式不对 / 用宽容解析会顺延出来的值（2026-13-45）→ 10001")
    void malformedDateIsRejected() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));

        assertThatThrownBy(() -> service.stats(query(null, "abc", "2026-02-07")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("from 不是合法的 ISO-8601 日期");
        assertThatThrownBy(() -> service.stats(query(null, "2026-13-45", "2026-02-07")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("from 不是合法的 ISO-8601 日期");
        verifyNoInteractions(kbStatsMapper);
    }

    @Test
    @DisplayName("kbId 不是数字 → 10001（走 IdUtils，不能让它冒成 500）")
    void malformedKbIdIsRejected() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        when(permissionService.canRead(any(), eq(9003L))).thenReturn(false);

        assertThatThrownBy(() -> service.stats(query("abc", "2026-02-01", "2026-02-07")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不是合法的数字 ID");
        verifyNoInteractions(kbStatsMapper);
    }

    @Test
    @DisplayName("传了 kbId 但无权 → 10003，且不查库（先判权限再花时间聚合）")
    void kbIdWithoutPermissionIsForbidden() {
        when(permissionService.canRead(any(), eq(9003L))).thenReturn(false);

        assertThatThrownBy(() -> service.stats(query("9003", "2026-02-01", "2026-02-07")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.FORBIDDEN);
        verifyNoInteractions(kbStatsMapper);
    }

    // ==================================================================
    // 二、指标计算
    // ==================================================================

    @Test
    @DisplayName("★ P95 取的是 nearest-rank 的第 ceil(0.95n) 个真实观测值，不插值")
    void p95UsesNearestRank() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        stubHappyPath();
        // n = 20 → ceil(0.95 × 20) = 19 → 升序第 19 个（0 基 offset = 18）。
        // 注意要把总数改成 20：stubHappyPath 里默认是 10，照抄的话这条断言验的是另一件事。
        RetrievalAggRow agg = new RetrievalAggRow();
        agg.setTotal(20L);
        agg.setHitCount(20L);
        agg.setRejectCount(0L);
        agg.setAvgLatency(10.5);
        when(kbStatsMapper.selectAgg(anyList(), any(), any())).thenReturn(agg);
        when(kbStatsMapper.selectLatencyAtOffset(anyList(), any(), any(), anyInt())).thenReturn(19);

        KbStatsVO vo = service.stats(query(null, "2026-02-01", "2026-02-07"));

        ArgumentCaptor<Integer> offset = ArgumentCaptor.forClass(Integer.class);
        verify(kbStatsMapper).selectLatencyAtOffset(anyList(), any(), any(), offset.capture());
        assertThat(offset.getValue()).as("0.95 × 20 向上取整 = 19，0 基即 18").isEqualTo(18);
        assertThat(vo.p95LatencyMs()).isEqualTo(19);
    }

    @Test
    @DisplayName("样本 1 条时 P95 就是那一条（不是 0，也不是第 2 个）")
    void p95WithSingleSample() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        stubHappyPath();
        RetrievalAggRow agg = new RetrievalAggRow();
        agg.setTotal(1L);
        agg.setHitCount(1L);
        agg.setRejectCount(0L);
        agg.setAvgLatency(88888.0);
        when(kbStatsMapper.selectAgg(anyList(), any(), any())).thenReturn(agg);
        when(kbStatsMapper.selectLatencyAtOffset(anyList(), any(), any(), anyInt())).thenReturn(88888);

        KbStatsVO vo = service.stats(query(null, "2026-01-01", "2026-01-31"));

        ArgumentCaptor<Integer> offset = ArgumentCaptor.forClass(Integer.class);
        verify(kbStatsMapper).selectLatencyAtOffset(anyList(), any(), any(), offset.capture());
        assertThat(offset.getValue()).isZero();
        assertThat(vo.p95LatencyMs()).isEqualTo(88888);
        assertThat(vo.avgLatencyMs()).isEqualTo(88888);
    }

    @Test
    @DisplayName("一条日志都没有 → P95 与均值都是 0，且那次 P95 查询根本不发")
    void zeroTotalSkipsP95Query() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        DocStatusCountRow doc = new DocStatusCountRow();
        doc.setDocCount(0L);
        doc.setReadyCount(null);            // 零行的 SUM(...) 真的是 NULL，不是 0
        when(kbStatsMapper.countDocByStatus(anyList())).thenReturn(doc);
        RetrievalAggRow agg = new RetrievalAggRow();
        agg.setTotal(0L);
        agg.setHitCount(null);
        agg.setRejectCount(null);
        agg.setAvgLatency(null);
        when(kbStatsMapper.selectAgg(anyList(), any(), any())).thenReturn(agg);
        when(kbStatsMapper.selectTrend(anyList(), any(), any())).thenReturn(List.of());
        when(kbStatsMapper.selectTopQueries(anyList(), any(), any(), anyInt())).thenReturn(List.of());

        KbStatsVO vo = service.stats(query(null, "2025-01-01", "2025-01-03"));

        assertThat(vo.docCoverage()).as("0/0 不能是 NaN，必须是 0").isZero();
        assertThat(vo.hitRate()).isZero();
        assertThat(vo.rejectRate()).isZero();
        assertThat(vo.avgLatencyMs()).isZero();
        assertThat(vo.p95LatencyMs()).isZero();
        assertThat(vo.topQueries()).isEmpty();
        assertThat(vo.trend()).hasSize(3);

        verify(kbStatsMapper, never()).selectLatencyAtOffset(anyList(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("比率四舍五入到 4 位小数（不是 16 位浮点噪声，否则真机对账永远对不上）")
    void ratesAreRoundedToFourDecimals() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        stubHappyPath();
        DocStatusCountRow doc = new DocStatusCountRow();
        doc.setDocCount(3L);
        doc.setReadyCount(2L);
        when(kbStatsMapper.countDocByStatus(anyList())).thenReturn(doc);
        RetrievalAggRow agg = new RetrievalAggRow();
        agg.setTotal(12L);
        agg.setHitCount(8L);
        agg.setRejectCount(3L);
        agg.setAvgLatency(3175.0);
        when(kbStatsMapper.selectAgg(anyList(), any(), any())).thenReturn(agg);

        KbStatsVO vo = service.stats(query(null, "2026-02-01", "2026-02-07"));

        assertThat(vo.docCoverage()).isEqualTo(0.6667);
        assertThat(vo.hitRate()).isEqualTo(0.6667);
        assertThat(vo.rejectRate()).isEqualTo(0.25);
        assertThat(vo.avgLatencyMs()).isEqualTo(3175);
    }

    @Test
    @DisplayName("均值按四舍五入取整（10.5 → 11，不是截断成 10）")
    void avgLatencyRoundsHalfUp() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        stubHappyPath();
        RetrievalAggRow agg = new RetrievalAggRow();
        agg.setTotal(20L);
        agg.setHitCount(20L);
        agg.setRejectCount(0L);
        agg.setAvgLatency(10.5);
        when(kbStatsMapper.selectAgg(anyList(), any(), any())).thenReturn(agg);

        assertThat(service.stats(query(null, "2026-02-01", "2026-02-07")).avgLatencyMs()).isEqualTo(11);
    }

    @Test
    @DisplayName("trend 范围内每一天一个点，没数据的那天补 0")
    void trendIsZeroFilled() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_ID));
        stubHappyPath();
        RetrievalTrendRow row = new RetrievalTrendRow();
        row.setStatDate(LocalDate.of(2026, 2, 2));
        row.setRequestCount(4L);
        row.setHitCount(3L);
        row.setRejectCount(1L);
        when(kbStatsMapper.selectTrend(anyList(), any(), any())).thenReturn(List.of(row));

        KbStatsVO vo = service.stats(query(null, "2026-02-01", "2026-02-03"));

        assertThat(vo.trend()).hasSize(3);
        assertThat(vo.trend().get(0).date()).isEqualTo("2026-02-01");
        assertThat(vo.trend().get(0).requestCount()).isZero();
        assertThat(vo.trend().get(1).date()).isEqualTo("2026-02-02");
        assertThat(vo.trend().get(1).requestCount()).isEqualTo(4);
        assertThat(vo.trend().get(1).hitRate()).isEqualTo(0.75);
        assertThat(vo.trend().get(1).rejectRate()).isEqualTo(0.25);
        assertThat(vo.trend().get(2).date()).isEqualTo("2026-02-03");
        assertThat(vo.trend().get(2).requestCount()).isZero();
    }

    @Test
    @DisplayName("日期格式固定是 yyyy-MM-dd（不受 Jackson 日期配置影响）")
    void trendDateFormatIsStable() {
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of());
        KbStatsVO vo = service.stats(query(null, "2026-01-05", "2026-01-05"));

        assertThat(vo.trend()).hasSize(1);
        assertThat(vo.trend().get(0).date())
                .isEqualTo(LocalDate.of(2026, 1, 5).format(DateTimeFormatter.ISO_LOCAL_DATE))
                .isEqualTo("2026-01-05");
    }

    private static KbStatsQuery query(String kbId, String from, String to) {
        KbStatsQuery q = new KbStatsQuery();
        q.setKbId(kbId);
        q.setFrom(from);
        q.setTo(to);
        return q;
    }
}
