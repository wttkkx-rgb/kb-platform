package com.itwangkai.kb.common.trace;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;

/**
 * 出站请求带上 {@code X-Trace-Id}，补齐"浏览器 → Java → Python"这条链的最后一跳。
 *
 * <p><b>之前只做了一半</b>：{@link TraceIdFilter} 只负责<b>入站</b>（上游带了就沿用、没带就生成），
 * {@code Result} 的 {@code traceId} 和日志里的 {@code %X{traceId}} 也都是靠它。
 * 但 Java 调 Python 时没有任何地方把这个头带出去 —— 结果是 Python 侧的日志自成一套编号，
 * 用户报一个 traceId 过来，只能查到 Java 这一段，后面就断了。
 *
 * <p>为什么读 {@code MDC} 而不是从参数传进来：traceId 的写入方只有 {@link TraceIdFilter}，
 * 读法也只有 {@link TraceId#current()} 一种（这是刻意的收敛，见 {@link TraceId} 的类注释）。
 * 拦截器上再加一个参数，等于给"怎么取 traceId"开出第二种口径。
 *
 * <p><b>快照语义的代价，必须知道</b>：MDC 是 ThreadLocal，只在<b>处理这次 HTTP 请求的那个线程</b>上
 * 有值。所以出站调用必须在请求线程上发起（本项目 {@code /api/ai/chat} 在返回 SSE 流之前就把
 * 请求交给 Python，正是这个原因）。真到了异步线程里，这里取到 {@code null}，
 * 只记一条 debug，不抛异常 —— 少一个排查用的头，不该让业务调用失败。
 */
@Slf4j
@Component
public class OutboundTraceInterceptor implements ClientHttpRequestInterceptor {

    @Override
    public ClientHttpResponse intercept(HttpRequest request,
                                        byte[] body,
                                        ClientHttpRequestExecution execution) throws IOException {
        String traceId = TraceId.current();
        if (request.getHeaders().containsHeader(TraceId.HEADER)) {
            // 调用方已经显式放了这个头 → 尊重它，不覆盖。
            // 场景：带原 traceId 回环（Python 回调 Java、Java 再调出去），此时沿用上游的值才是对的，
            // 覆盖成"当前请求的 traceId"反而会把两条链路接错。
            //
            // 【Spring 7 的坑】HttpHeaders 在 6.x 里是 MultiValueMap（Map<String,List<String>>），
            // 到 7.0 已经**不再实现 Map** —— containsKey/get 这些方法一个都没有了，
            // 换成 containsHeader/getFirst。照抄 6.x 的写法编译就过不去。
            // 头名匹配是大小写不敏感的（有测试钉住这个前提）。
            log.debug("出站请求已自带 {}，保持原值", TraceId.HEADER);
        } else if (StringUtils.hasText(traceId)) {
            request.getHeaders().set(TraceId.HEADER, traceId);
        } else {
            log.debug("出站请求没有可透传的 traceId（不在请求线程上？），本次不带 {} 头",
                    TraceId.HEADER);
        }
        return execution.execute(request, body);
    }
}
