package com.itwangkai.kb.common.trace;

import org.slf4j.MDC;

/**
 * traceId 的「契约」——键名、头名、取法都收敛在这里，别在别处再写一遍字符串字面量。
 *
 * <p>为什么值钱的是一致性：日志模式里的 {@code %X{traceId}}、响应体里的
 * {@link com.itwangkai.kb.common.result.Result#getTraceId()}、出站调用 Python 侧时带的
 * {@code X-Trace-Id} 头 —— 三处必须是同一个键、同一个值，否则出问题时你手里那个数
 * 在日志里搜不到，链路就断了。
 *
 * <p>写入方只有一个：{@link TraceIdFilter}。业务代码只管取，不要往 MDC 里塞。
 */
public final class TraceId {

    /** MDC 中的键名。与日志模式 {@code %X{traceId}} 严格一致，改名要两处一起改。 */
    public static final String MDC_KEY = "traceId";

    /** 跨服务透传用的 HTTP 头名。上游（网关/前端/Python 侧）带这个头进来，本服务沿用；不带则本服务生成。 */
    public static final String HEADER = "X-Trace-Id";

    private TraceId() {
    }

    /**
     * 取当前线程（当前请求）的 traceId。
     *
     * @return 请求线程内返回非空值；在非请求线程（如定时任务、MQ 消费线程）里返回 {@code null}
     */
    public static String current() {
        return MDC.get(MDC_KEY);
    }
}
