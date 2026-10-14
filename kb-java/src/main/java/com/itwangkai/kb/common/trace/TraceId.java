package com.itwangkai.kb.common.trace;

import org.slf4j.MDC;
import org.springframework.util.StringUtils;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * traceId 的「契约」——键名、头名、取法都收敛在这里，别在别处再写一遍字符串字面量。
 *
 * <p>为什么值钱的是一致性：日志模式里的 {@code %X{traceId}}、响应体里的
 * {@link com.itwangkai.kb.common.result.Result#getTraceId()}、出站调用 Python 侧时带的
 * {@code X-Trace-Id} 头 —— 三处必须是同一个键、同一个值，否则出问题时你手里那个数
 * 在日志里搜不到，链路就断了。
 *
 * <p>写入方只有两个：{@link TraceIdFilter}（请求入口）与 {@link #generate()}
 * （没有请求上下文时的兜底，见 {@link #sanitize(String)} 那段说明）。
 * 业务代码只管取，不要往 MDC 里塞。
 *
 * <p><b>「什么算合规的 traceId」这条规则也在这里，只有一份。</b>
 * 它同时被三处使用：入站沿用上游的头、出站透传给 Python 的头、
 * 以及 {@code #37} 把 Python 上报的 body 字段落库前。抄成三份的话，
 * 最典型的坏结果是"某个值能过 X 请求但过不了 Y 路径" —— 表现为同一个 traceId
 * 一半日志能搜到、一半搜不到。
 */
public final class TraceId {

    /** MDC 中的键名。与日志模式 {@code %X{traceId}} 严格一致，改名要两处一起改。 */
    public static final String MDC_KEY = "traceId";

    /** 跨服务透传用的 HTTP 头名。上游（网关/前端/Python 侧）带这个头进来，本服务沿用；不带则本服务生成。 */
    public static final String HEADER = "X-Trace-Id";

    /**
     * traceId 允许的字符。
     *
     * <p>收得这么紧是因为它<b>会进日志</b>：含换行的值能在日志里伪造出整行假记录
     * （log injection），超长值能把日志撑爆。它是外部可控输入，不是自己生成的就一定干净。
     */
    private static final Pattern SAFE_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");

    /** 长度上限 64，与 {@code ai_retrieval_log.trace_id VARCHAR(64)} 对齐 */
    public static final int MAX_LENGTH = 64;

    /** 生成的 traceId 位数：16 位十六进制 = 64 bit 随机，碰撞概率可忽略 */
    private static final int GENERATED_LENGTH = 16;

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

    /**
     * 校验并规范化一个外部传来的 traceId。
     *
     * <p>合规 → 去空白后的值；不合规 → {@code null}（<b>调用方自己决定是丢弃还是改用别的</b>）。
     *
     * <p>为什么不抛异常：三处调用方的处置完全不同 —— 请求入口是"换成自己生成的"、
     * 出站透传是"这次不带这个头"、日志上报是"改用头里那个"。抛异常会强迫它们在
     * 一个本不是错误的分支上写 try-catch。
     */
    public static String sanitize(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String value = raw.trim();
        if (value.length() > MAX_LENGTH || !SAFE_PATTERN.matcher(value).matches()) {
            return null;
        }
        return value;
    }

    /**
     * 生成一个新的 traceId（16 位十六进制）。
     *
     * <p>公开它是因为存在"确实没有请求上下文"的场合：比如 {@code #37} 的日志上报
     * 在极端情况下（过滤器顺序被改动、或从非请求线程调用）取不到 MDC 里的值，
     * 而 {@code ai_retrieval_log.trace_id} 是 {@code NOT NULL}。宁可补一个对不上任何链路的
     * 随机值、并记一条 WARN，也不能因为一个辅助字段把整条日志丢掉。
     */
    public static String generate() {
        return UUID.randomUUID().toString()
                .replace("-", "")
                .substring(0, GENERATED_LENGTH);
    }
}
