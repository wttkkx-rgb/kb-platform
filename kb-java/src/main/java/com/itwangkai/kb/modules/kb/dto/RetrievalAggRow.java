package com.itwangkai.kb.modules.kb.dto;

import lombok.Data;

/**
 * {@code ai_retrieval_log} 在时间窗口内的聚合行（{@code KbStatsMapper.xml} 的 resultType）。
 *
 * <p>一次查询取回 {@code §3.3.6} 需要的四个标量：总数（三个比率的分母）、
 * 命中数、拒答数、平均延迟。<b>不在这里取 P95</b> —— 见 {@code KbStatsMapper#selectLatencyAtOffset}
 * 的注释（MySQL 没有 {@code PERCENTILE_CONT}，而 H2/MySQL 都认的
 * {@code LIMIT 1 OFFSET n} 要先用总数算出 n，所以 P95 必然是第二个查询）。
 *
 * <p><b>三个 {@code SUM(...)} 都可空，且零行时一定是 {@code null}</b>：
 * 窗口里一条日志都没有时 {@code COUNT(*)} 是 0，而三个 {@code SUM} 全是 {@code NULL}。
 * 用包装类型收下来、服务层兜底成 0；声明成基本类型就是 NPE。
 * 这与 {@code DocStatusCountRow} 是同一个坑，不是重复写明，是两处都得守。
 *
 * <p>{@code avgLatency} 用 {@code Double}：MySQL 的 {@code AVG(INT)} 返回
 * {@code DECIMAL}，MyBatis 按 {@code Double} 取会走 {@code getDouble} 做一次数值转换，
 * 精度上完全够（毫秒级整数求平均，误差远小于 1）。要精确到"分"就用 {@code BigDecimal}，
 * 但这里的输出本来就要四舍五入成 {@code int}（契约是 {@code avgLatencyMs: int}），
 * 用 {@code BigDecimal} 只是把转换挪个地方。
 */
@Data
public class RetrievalAggRow {

    /** 窗口内检索总次数（可能为 0，不会是 null） */
    private Long total;

    /** {@code hit = 1} 的次数；零行时 {@code null} */
    private Long hitCount;

    /** {@code rejected = 1} 的次数；零行时 {@code null} */
    private Long rejectCount;

    /** 平均延迟（ms）；零行时 {@code null} */
    private Double avgLatency;
}
