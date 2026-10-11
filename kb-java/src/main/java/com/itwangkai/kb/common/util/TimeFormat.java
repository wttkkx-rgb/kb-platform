package com.itwangkai.kb.common.util;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 时间输出格式。文档 §1.6 约定：ISO-8601 <b>带时区</b>，如 {@code 2026-09-22T10:42:29+08:00}。
 *
 * <p>为什么要在 DTO 里把时间转成 String，而不是直接返回 {@code LocalDateTime}：
 * {@code LocalDateTime} 序列化出来是 {@code 2026-09-22T10:42:29}，<b>没有时区偏移</b>。
 * 前端 {@code new Date("2026-09-22T10:42:29")} 在部分浏览器里按"本地时间"解析、
 * 在另一些里按 UTC 解析，同一个字符串在不同浏览器显示差 8 小时 —— 这类问题只在
 * 跨时区或换浏览器时才暴露，非常难查。带上 {@code +08:00} 就没有歧义。
 *
 * <p>数据库存的是 {@code DATETIME(3)}（不带时区），语义上就是"服务器本地时间"，
 * 所以这里按 JVM 默认时区补上偏移量。JDBC URL 里已设 {@code serverTimezone=Asia/Shanghai}，
 * 两边一致。
 */
public final class TimeFormat {

    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private TimeFormat() {
    }

    /** {@code LocalDateTime} → 带时区偏移的 ISO-8601 字符串；入参为 null 时返回 null。 */
    public static String iso(LocalDateTime time) {
        if (time == null) {
            return null;
        }
        return OffsetDateTime.of(time, ZoneId.systemDefault().getRules().getOffset(time))
                .format(ISO_OFFSET);
    }
}
