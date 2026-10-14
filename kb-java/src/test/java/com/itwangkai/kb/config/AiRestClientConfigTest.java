package com.itwangkai.kb.config;

import com.itwangkai.kb.common.trace.OutboundTraceInterceptor;
import com.itwangkai.kb.common.trace.TraceId;
import com.itwangkai.kb.config.properties.AiProperties;
import com.itwangkai.kb.support.StubHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 出站客户端的装配验收：配置绑定、缺配置直接拒绝启动、{@code X-Trace-Id} 透传、两个超时口径。
 *
 * <p>用 {@link ApplicationContextRunner} 而不是 {@code @SpringBootTest}：本类只关心
 * {@link RestClientConfig} 这一个装配类，不需要 Web 容器、不需要数据库、更不需要 JWT 密钥。
 * 拉一整套上下文来测三行装配，跑一次要十几秒，还容易被别的配置问题带红。
 *
 * <p>涉及"头到底发出去了没有""超时到底生效了没有"的用例都真起桩（{@link StubHttpServer}）——
 * 这两件事都发生在 HTTP 客户端内部，mock 掉客户端就变成在测替身自己。
 */
@DisplayName("出站客户端装配（config/RestClientConfig）")
class AiRestClientConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RestClientConfig.class)
            .withBean(OutboundTraceInterceptor.class);

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    @DisplayName("kb.ai.* 绑定成功，'3s' 这类时长写法能解析")
    void bindsAiProperties() {
        runner.withPropertyValues(
                        "kb.ai.base-url=http://127.0.0.1:18000",
                        "kb.ai.connect-timeout=1s",
                        "kb.ai.read-timeout=61s",
                        "kb.ai.chat-read-timeout=121s",
                        "kb.ai.max-attempts=3")
                .run(context -> {
                    assertThat(context.getStartupFailure()).as("装配不该失败").isNull();
                    AiProperties props = context.getBean(AiProperties.class);
                    assertThat(props.getBaseUrl()).isEqualTo("http://127.0.0.1:18000");
                    assertThat(props.getConnectTimeout()).isEqualTo(Duration.ofSeconds(1));
                    assertThat(props.getReadTimeout()).isEqualTo(Duration.ofSeconds(61));
                    assertThat(props.getChatReadTimeout()).isEqualTo(Duration.ofSeconds(121));
                    assertThat(props.getMaxAttempts()).isEqualTo(3);
                });
    }

    @Test
    @DisplayName("只给 base-url 时，其余取文档 §4.4 的 3s / 60s / 120s / 重试一次")
    void appliesDocumentedDefaults() {
        runner.withPropertyValues("kb.ai.base-url=http://127.0.0.1:18000")
                .run(context -> {
                    assertThat(context.getStartupFailure()).as("装配不该失败").isNull();
                    AiProperties props = context.getBean(AiProperties.class);
                    assertThat(props.getConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
                    assertThat(props.getReadTimeout()).isEqualTo(Duration.ofSeconds(60));
                    assertThat(props.getChatReadTimeout()).isEqualTo(Duration.ofSeconds(120));
                    assertThat(props.getMaxAttempts()).isEqualTo(2);
                });
    }

    @Test
    @DisplayName("缺 kb.ai.base-url → 直接启动失败，报错里点名这个配置项")
    void missingBaseUrlFailsFast() {
        runner.run(context -> {
            assertThat(context.getStartupFailure()).as("少了 base-url 就该起不来").isNotNull();
            assertThat(context.getStartupFailure()).getRootCause()
                    .hasMessageContaining("kb.ai.base-url");
        });
    }

    @Test
    @DisplayName("超时配成 0 → 也拒绝启动（不能悄悄退化成'永不超时'）")
    void zeroTimeoutFailsFast() {
        runner.withPropertyValues(
                        "kb.ai.base-url=http://127.0.0.1:18000",
                        "kb.ai.read-timeout=0s")
                .run(context -> {
                    assertThat(context.getStartupFailure()).isNotNull();
                    assertThat(context.getStartupFailure()).getRootCause()
                            .hasMessageContaining("kb.ai.read-timeout");
                });
    }

    @Test
    @DisplayName("MDC 里有 traceId → 出站请求真的带上了 X-Trace-Id")
    void passesTraceIdHeader() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(request -> StubHttpServer.Answer.json("{}"))) {
            runner.withPropertyValues("kb.ai.base-url=" + stub.baseUrl())
                    .run(context -> {
                        assertThat(context.getStartupFailure()).as("装配不该失败").isNull();
                        MDC.put(TraceId.MDC_KEY, "itwangkai-0001");

                        String body = context.getBean(RestClientConfig.NON_STREAMING, RestClient.class)
                                .post().uri("/ai/retrieve").retrieve().body(String.class);

                        assertThat(body).isEqualTo("{}");
                        assertThat(stub.requestCount()).as("桩应当收到且只收到一次请求").isEqualTo(1);
                        assertThat(stub.lastRequest().header(TraceId.HEADER))
                                .as("出站没带 X-Trace-Id，Python 侧的日志就对不上号了")
                                .isEqualTo("itwangkai-0001");
                    });
        }
    }

    @Test
    @DisplayName("不在请求线程上（MDC 空）→ 不硬塞一个头，也不报错")
    void omitsTraceIdHeaderWhenMdcEmpty() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(request -> StubHttpServer.Answer.json("{}"))) {
            runner.withPropertyValues("kb.ai.base-url=" + stub.baseUrl())
                    .run(context -> {
                        MDC.clear();
                        context.getBean(RestClientConfig.NON_STREAMING, RestClient.class)
                                .post().uri("/ai/retrieve").retrieve().body(String.class);

                        assertThat(stub.lastRequest().header(TraceId.HEADER)).isNull();
                    });
        }
    }

    @Test
    @DisplayName("调用方自己放的头优先，不被 MDC 里的值覆盖")
    void keepsCallerProvidedTraceId() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(request -> StubHttpServer.Answer.json("{}"))) {
            runner.withPropertyValues("kb.ai.base-url=" + stub.baseUrl())
                    .run(context -> {
                        MDC.put(TraceId.MDC_KEY, "current-request-trace");
                        context.getBean(RestClientConfig.NON_STREAMING, RestClient.class)
                                .post().uri("/ai/retrieve")
                                .header(TraceId.HEADER, "caller-supplied")
                                .retrieve().body(String.class);

                        assertThat(stub.lastRequest().header(TraceId.HEADER)).isEqualTo("caller-supplied");
                    });
        }
    }

    @Test
    @DisplayName("前提：头名匹配大小写不敏感 —— 拦截器靠它判断'调用方是不是已经放过这个头'")
    void headerLookupIsCaseInsensitive() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(TraceId.HEADER, "abc");

        assertThat(headers.containsHeader("x-trace-id"))
                .as("Spring 7 的 HttpHeaders 不再实现 Map（只能用 containsHeader/getFirst），"
                        + "如果它变成大小写敏感，拦截器就会看漏调用方放的头、把回环的 traceId 覆盖掉")
                .isTrue();
    }

    @Test
    @DisplayName("两个客户端的读取超时确实不同：普通 3s 跑得过，SSE 150ms 被掐")
    void twoClientsUseDifferentReadTimeouts() throws IOException {
        // 桩先等 500ms 再发响应头：普通的那个（3s）等得起，SSE 那个（150ms）等不起。
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.text("late").delayed(500L))) {
            runner.withPropertyValues(
                            "kb.ai.base-url=" + stub.baseUrl(),
                            "kb.ai.read-timeout=3s",
                            "kb.ai.chat-read-timeout=150ms")
                    .run(context -> {
                        assertThat(context.getStartupFailure()).as("装配不该失败").isNull();
                        RestClient normal = context.getBean(RestClientConfig.NON_STREAMING, RestClient.class);
                        RestClient streaming = context.getBean(RestClientConfig.STREAMING, RestClient.class);

                        assertThat(normal.get().uri("/ai/retrieve").retrieve().body(String.class))
                                .as("普通客户端用的是 kb.ai.read-timeout，不该被掐")
                                .isEqualTo("late");

                        assertThatThrownBy(() ->
                                streaming.post().uri("/ai/chat").retrieve().body(String.class))
                                .as("SSE 客户端用的是 kb.ai.chat-read-timeout，150ms 应当超时")
                                .isInstanceOf(ResourceAccessException.class);
                    });
        }
    }
}
