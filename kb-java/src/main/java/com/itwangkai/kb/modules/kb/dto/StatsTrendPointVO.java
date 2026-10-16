package com.itwangkai.kb.modules.kb.dto;

/**
 * {@code /api/kb/stats} 响应里 {@code trend[]} 的一个点（文档 §3.3.6）。
 *
 * <p><b>{@code date} 用 {@code String} 而不是 {@code LocalDate}：</b>
 * 序列化结果两者其实一样（{@code "2026-09-16"}），但用 String 时格式由服务层
 * 那一处 {@code DateTimeFormatter.ISO_LOCAL_DATE} 决定，不受 Jackson 的日期配置影响
 * —— 这个字段的消费者是 ECharts，它要的就是一个能直接当 X 轴类目的字符串。
 * 哪天有人给全局配了 {@code WRITE_DATES_AS_TIMESTAMPS}，{@code LocalDate} 会变成
 * {@code [2026,9,16]}，前端图表静默错位；String 不会。
 *
 * <p><b>为什么后端要补零</b>（范围内没请求的那天也返回一个 0 值点）：
 * 契约说的是"按天的序列，供 ECharts 出图"。稀疏返回的话前端得自己拿 {@code from}/{@code to}
 * 重建日期轴、再和返回的点做左连接 —— 每个前端都写一遍、还容易把"这天没数据"和
 * "这天不在窗口里"搞混（表现成 X 轴缺一格，很难发现）。而后端补零不引入任何未知信息：
 * 日期轴本来就由入参确定，"这天 0 次请求"是如实陈述。
 *
 * @param date         日期，{@code yyyy-MM-dd}
 * @param requestCount 当天检索次数
 * @param hitRate      当天命中率，0~1，4 位小数；当天无请求时为 0
 * @param rejectRate   当天拒答率，0~1，4 位小数；当天无请求时为 0
 */
public record StatsTrendPointVO(String date,
                                long requestCount,
                                double hitRate,
                                double rejectRate) {
}
