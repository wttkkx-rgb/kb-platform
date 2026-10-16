package com.itwangkai.kb.modules.kb.dto;

import lombok.Data;

/**
 * {@code GET /api/kb/stats} 的查询参数（文档 §3.3.6）。
 *
 * <p><b>三个字段全是 {@code String}，也不带 Bean Validation 注解 —— 刻意的。</b>
 * 它们都需要"先判空、再解析、解析失败要给出<b>具体哪个字段、什么样的值</b>不合法"，
 * 而这些都由 {@code KbStatsServiceImpl} 手写完成，理由有两条：
 * <ul>
 *   <li>{@code kbId} 要走 {@code IdUtils#parseLong}，才能把"不是数字"变成
 *       {@code 10001} 而不是 500（见 {@code IdUtils} 的类注释）；
 *   <li>{@code from} / {@code to} 要在解析之后做<b>跨字段</b>校验（{@code from} 不能晚于
 *       {@code to}、窗口不能超过上限），注解表达不了。
 * </ul>
 * 两边都写就会有两套口径（注解说"格式对"，服务层说"格式错"），不如只留一处。
 *
 * <p><b>为什么不是 {@code LocalDate} 类型让 Spring 自己转</b>：转换失败时 Spring 抛的是
 * {@code MethodArgumentTypeMismatchException}，落到全局异常处理器里是 400 + 10001 没错，
 * 但<b>错误文案里带不出字段名和非法值</b>。这个接口的参数只有三个，
 * 手写一遍成本很低，换来的是一条能直接贴给前端看的报错。
 */
@Data
public class KbStatsQuery {

    /**
     * 知识库 ID。<b>不传</b>表示统计当前用户可见的全部知识库。
     *
     * <p>传了就要对该库有 READ 权限，否则 {@code 10003}（见实现类的 {@code resolveScope}）。
     */
    private String kbId;

    /** 起始日期（含），ISO-8601 日期（{@code yyyy-MM-dd}）。不传 = 默认近 7 天 */
    private String from;

    /** 结束日期（<b>含</b>），同上。不传 = 今天 */
    private String to;
}
