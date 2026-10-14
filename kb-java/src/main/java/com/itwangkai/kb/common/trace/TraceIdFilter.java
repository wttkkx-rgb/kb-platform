package com.itwangkai.kb.common.trace;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 请求入口：给每个请求分配一个 traceId 并写进 MDC，请求结束时清理。
 *
 * <p>这是 {@link com.itwangkai.kb.common.result.Result} 里那个 {@code traceId} 字段的<b>唯一来源</b>。
 * 没有它，响应体里永远是 {@code "traceId": null}，跨服务查问题时无从下手。
 *
 * <p>三件事按顺序做：
 * <ol>
 *   <li><b>取</b>：上游带了 {@code X-Trace-Id} 就沿用（同一笔调用在 Java 与 Python 两侧是同一个值）；
 *       没带或格式不合法就本服务生成一个 16 位十六进制串。</li>
 *   <li><b>写</b>：放进 MDC，日志模式里的 {@code %X{traceId}} 就会打出来；同时回写响应头，
 *       前端把它记进报错信息，用户报一个数就能在日志里定位整条链路。</li>
 *   <li><b>清</b>：{@code finally} 里必须 {@code MDC.remove}。Tomcat 的工作线程是复用的，
 *       不清掉的话下一个请求会继承上一个请求的 traceId —— 日志会串成一团，比没有还糟。</li>
 * </ol>
 *
 * <p><b>为什么不信任上游传来的值</b>：它是外部可控输入，直接塞进 MDC 会进日志。
 * 含换行的值可以在日志里伪造出整行假记录（log injection），超长值能把日志撑爆。
 * 判据本身放在 {@link TraceId#sanitize(String)} —— 同一个规则出站透传给 Python、
 * 以及 {@code #37} 落库前都还要用一次，抄成多份就一定会走歪。这里只负责"不合规就换掉"。
 *
 * <p>排在最高优先级：任何其它过滤器、拦截器、控制器里打的日志都应该带上 traceId。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String incoming = request.getHeader(TraceId.HEADER);
        String trusted = TraceId.sanitize(incoming);
        String traceId = trusted != null ? trusted : TraceId.generate();

        MDC.put(TraceId.MDC_KEY, traceId);
        response.setHeader(TraceId.HEADER, traceId);

        if (trusted == null && StringUtils.hasText(incoming)) {
            // 刻意不打印原值本身，只打长度 —— 那正是可能被用来伪造日志的内容
            log.warn("上游传来的 {} 不合规（长度={}），已改用服务端生成的 traceId={}",
                    TraceId.HEADER, incoming.length(), traceId);
        }

        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(TraceId.MDC_KEY);
        }
    }
}
