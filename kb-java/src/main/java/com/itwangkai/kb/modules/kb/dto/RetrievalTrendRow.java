package com.itwangkai.kb.modules.kb.dto;

import lombok.Data;

import java.time.LocalDate;

/**
 * {@code ai_retrieval_log} 按天聚合的一行（{@code KbStatsMapper.xml} 的 resultType）。
 *
 * <p><b>只包含"那天真的有检索"的日期</b>，稀疏的。补零是服务层做的事
 * （理由见 {@code StatsTrendPointVO} 的类注释）—— 不在这里用 SQL 造日期序列，
 * 因为"生成连续日期"在 MySQL 8 要写递归 CTE，H2 又认的是另一种写法，
 * 而这件事在 Java 里就是一个 {@code for} 循环。
 *
 * <p><b>{@code statDate} 是 {@code LocalDate}</b>，SQL 里用
 * {@code CAST(created_at AS DATE)} 取 —— 刻意不用 MySQL 的 {@code DATE()} 函数，
 * 因为 <b>H2 2.x 已经删掉了 {@code DATE()} 这个函数</b>，只在 MySQL 上跑得通的
 * 写法会让整套测试红掉。{@code CAST} 两边都认。
 *
 * @see KbStatsVO#trend()
 */
@Data
public class RetrievalTrendRow {

    /** 那一天（无时区，取自 {@code created_at} 的日期部分） */
    private LocalDate statDate;

    /** 当天检索次数 */
    private Long requestCount;

    /** 当天 {@code hit = 1} 的次数；理论上不会为 null（有行就有 COUNT），兜底仍做 */
    private Long hitCount;

    /** 当天 {@code rejected = 1} 的次数 */
    private Long rejectCount;
}
