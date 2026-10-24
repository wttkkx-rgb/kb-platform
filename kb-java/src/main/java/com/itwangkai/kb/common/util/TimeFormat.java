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
 * <p><b>时区用固定的 {@link #BIZ_ZONE}，不跟 JVM 默认时区走</b>（2026-10-24 修）：
 * 数据库存的是 {@code DATETIME(3)}（不带时区），语义是"应用进程的本地时间"。
 * 如果进程跑在 UTC（CI runner、或生产服务器忘了设时区），`ZoneId.systemDefault()`
 * 会把 UTC 时刻标成 {@code +00:00}，前端按中国时区显示就差 8 小时 —— 而文档 §1.6
 * 明确要求 {@code +08:00}。时区是<b>业务事实</b>（面向国内企业），不是部署事实。
 *
 * <p><b>配套要求（务必遵守，否则偏移标注与实际内容仍然会错 8 小时）</b>：
 * Java 进程必须运行在 {@code Asia/Shanghai} 时区 —— 启动参数
 * {@code -Duser.timezone=Asia/Shanghai} 或环境变量 {@code TZ=Asia/Shanghai}，
 * JDBC URL 的 {@code serverTimezone=Asia/Shanghai} 同时保持。这样"库里的
 * {@code LocalDateTime}、进程时区、这里标注的偏移"三者一致。
 */
public final class TimeFormat {

    /** 业务时区：全公司统一中国标准时间。换地区部署时只改这一处。 */
    private static final ZoneId BIZ_ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private TimeFormat() {
    }

    /** {@code LocalDateTime} → 带时区偏移的 ISO-8601 字符串；入参为 null 时返回 null。 */
    public static String iso(LocalDateTime time) {
        if (time == null) {
            return null;
        }
        return OffsetDateTime.of(time, BIZ_ZONE.getRules().getOffset(time))
                .format(ISO_OFFSET);
    }
}
