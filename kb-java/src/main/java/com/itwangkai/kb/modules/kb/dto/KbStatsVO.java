package com.itwangkai.kb.modules.kb.dto;

import java.util.List;

/**
 * {@code GET /api/kb/stats} 的响应体（文档 §3.3.6 的 7 个字段，一个不多一个不少）。
 *
 * <p><b>五个标量的取值范围与"没有数据时是什么"</b>：
 * <ul>
 *   <li>三个比率（{@code docCoverage} / {@code hitRate} / {@code rejectRate}）都是
 *       {@code 0~1} 的 {@code double}，<b>分母为 0 时返回 0 而不是 null、也不是 NaN</b>。
 *       原因很实际：这三个值直接喂给前端画图，{@code null} 会和 0 一样被画成 0，
 *       但 {@code NaN} 会序列化成 {@code "NaN"} 这种非法 JSON（或直接抛异常），
 *       让整个看板打不开。"没有文档"和"命中率为 0"在展示上本来就该长一样。</li>
 *   <li>两个延迟（{@code avgLatencyMs} / {@code p95LatencyMs}）是 {@code int}，
 *       单位毫秒，<b>没有检索时返回 0</b>（同上，不返回 null）。</li>
 * </ul>
 *
 * <p><b>三个比率一律四舍五入到 4 位小数</b>（例如 {@code 0.857142857… → 0.8571}）。
 * 不截位的话 JSON 里会出现 {@code 0.8571428571428571} 这种 16 位小数：
 * 它对前端没意义，却会让真机验证脚本的"拿 SQL 自己算一遍再比"永远对不上
 * （两边的浮点运算顺序不同，末位必然有差）。4 位小数是"够区分、又稳定"的折中点。
 *
 * <p><b>{@code hitRate} 与 {@code rejectRate} 不是互补的</b>（两者之和不等于 1）。
 * 它们是两个独立的布尔标记：{@code hit} 记"有没有召回"，{@code rejected} 记"答没答"。
 * 「召回了 3 个片段但模型仍然判定依据不足而拒答」是真实存在的一类 bad case，
 * 把它强行凑成互补会把这个信号抹掉。
 *
 * @param docCoverage   文档覆盖率 = {@code readyCount / docCount}，0~1。
 *                      {@code docCount} 是<b>未删除</b>的文档总数（含 PENDING / FAILED），
 *                      {@code readyCount} 是其中 {@code status = READY} 的。
 *                      <b>口径提醒</b>：它衡量的是"库里的文档处理得怎么样"，与"检索质量"无关 ——
 *                      一个 100% 覆盖率的库完全可能命中率很低（切得碎、没切开）。
 *                      两个数并排看才有意义。
 * @param hitRate       命中率 = 有召回的检索次数 / 总检索次数
 * @param rejectRate    拒答率 = {@code rejected = 1} 的次数 / 总检索次数（对应业务码 {@code 40003}）
 * @param avgLatencyMs  平均端到端延迟（含 LLM），毫秒
 * @param p95LatencyMs  P95 延迟，毫秒。<b>取法是 nearest-rank</b>：升序排在第
 *                      {@code ceil(0.95 × n)} 个的值。<b>不是插值</b> —— 插值会算出一个
 *                      库里根本没人遇到过的延迟值，而这个数被用来回答"最慢的那批人等了多久"，
 *                      应该是个真实观测值。样本只有 1 条时 p95 = 那一条（不是 0）。
 * @param trend         按天的序列，见 {@link StatsTrendPointVO}。<b>范围内每一天都有，
 *                      没有请求的天补 0</b>，日期升序。
 * @param topQueries    Top 20 高频问题，见 {@link StatsTopQueryVO}。没有检索时是空数组
 */
public record KbStatsVO(double docCoverage,
                        double hitRate,
                        double rejectRate,
                        int avgLatencyMs,
                        int p95LatencyMs,
                        List<StatsTrendPointVO> trend,
                        List<StatsTopQueryVO> topQueries) {

    /** 全部为 0 的响应（用户没有任何可见库时用），趋势仍按范围补零 */
    public static KbStatsVO empty(List<StatsTrendPointVO> zeroTrend) {
        return new KbStatsVO(0.0, 0.0, 0.0, 0, 0, zeroTrend, List.of());
    }
}
