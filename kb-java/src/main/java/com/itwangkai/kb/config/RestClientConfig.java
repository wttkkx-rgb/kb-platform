package com.itwangkai.kb.config;

import com.itwangkai.kb.common.trace.OutboundTraceInterceptor;
import com.itwangkai.kb.config.properties.AiProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * 调用 Python（{@code kb-ai}）的出站客户端装配（文档 §5.1 的 {@code config/RestClientConfig}）。
 *
 * <p>本类<b>只做装配，不写业务</b>：地址、超时、重试参数全部来自 {@link AiProperties}，
 * 真正的"调哪个路径、怎么翻译错误"在 {@code ai/AiClient} 里。
 *
 * <p><b>为什么用 JDK 自带的 {@link HttpClient}，不引第三方的</b>：
 * 常见的组合是 {@code httpclient5}（Apache）或 OkHttp，两者都要多一个依赖和一套版本管理。
 * Spring 6.1 起自带的 {@code JdkClientHttpRequestFactory} 已能满足本项目全部需求
 * —— 连接超时、读取超时、以及 SSE 需要的流式响应体（{@code getBody()} 拿到的是
 * 未被缓冲的 {@code InputStream}）。少一个依赖就少一处将来要跟着升级的东西。
 * （本机 JDK 25，{@code java.net.http} 早已稳定。）
 *
 * <p><b>为什么是两个 Bean 而不是一个</b>：读取超时在工厂上是<b>整条客户端一个值</b>
 * （JDK 的 {@code HttpRequest.timeout} 即如此），而文档 §4.4 要求普通接口 60s、SSE 120s。
 * 与其在每次调用前重新装配一个客户端，不如在启动时就把两种超时各装配好 ——
 * 调用方拿到哪个 Bean，超时口径就是确定的，不会出现"忘了改超时"这种事。
 * 代价是注入时必须写 {@code @Qualifier}；普通的那个标了 {@code @Primary}，
 * 让"绝大多数调用"不需要考虑这件事。
 */
@Configuration
@EnableConfigurationProperties(AiProperties.class)
@RequiredArgsConstructor
public class RestClientConfig {

    /**
     * 普通调用（{@code /ai/ingest}、{@code /ai/retrieve}）用的 Bean 名。
     *
     * <p>常量导出来是给调用方写 {@code @Qualifier} 用的 —— 字符串字面量写错要到启动时才发现，
     * 编译期常量写错是编译不过。
     */
    public static final String NON_STREAMING = "aiRestClient";

    /** SSE 调用（{@code /ai/chat}）用的 Bean 名。 */
    public static final String STREAMING = "aiSseRestClient";

    private final AiProperties aiProperties;
    private final OutboundTraceInterceptor traceInterceptor;

    /** 普通出站客户端：读取超时 {@code kb.ai.read-timeout}（默认 60s）。 */
    @Bean(NON_STREAMING)
    @Primary
    public RestClient aiRestClient() {
        return build(aiProperties.getReadTimeout());
    }

    /** SSE 出站客户端：读取超时 {@code kb.ai.chat-read-timeout}（默认 120s）。 */
    @Bean(STREAMING)
    public RestClient aiSseRestClient() {
        return build(aiProperties.getChatReadTimeout());
    }

    private RestClient build(Duration readTimeout) {
        // 自检放在装配入口：少了 kb.ai.base-url 就直接启动失败，不让它变成"某个用户点一下才炸"的运行时故障。
        aiProperties.validate();

        HttpClient jdkHttpClient = HttpClient.newBuilder()
                .connectTimeout(aiProperties.getConnectTimeout())
                // 不带 redirect 策略：Python 侧是内网服务，重定向意味着地址配错了，
                // 悄悄跟随只会把错误藏起来（默认 NEVER，这里显式写出来表明是刻意的）。
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdkHttpClient);
        factory.setReadTimeout(readTimeout);

        return RestClient.builder()
                .baseUrl(aiProperties.getBaseUrl())
                .requestFactory(factory)
                // 出站透传 X-Trace-Id，让 Python 侧的日志能和 Java 侧对上（见拦截器的类注释）
                .requestInterceptor(traceInterceptor)
                .build();
    }
}
