package com.itwangkai.kb.security;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * actuator 暴露面测试用的极简 HTTP 客户端。
 *
 * <p><b>为什么不用 {@code TestRestTemplate}</b>：这里要断言的正是状态码本身（401 / 403），
 * 而带错误处理的测试客户端会把非 2xx 抛成异常或吞掉响应体，断言反而绕。
 * JDK 自带的 {@link HttpClient} 对非 2xx 一视同仁地返回状态码，最直白。
 *
 * <p><b>它不会走代理</b>：JDK 的 {@code HttpClient} 只认 {@code ProxySelector} 的系统属性
 * （{@code http.proxyHost} 之类），**不读 {@code HTTP_PROXY} 环境变量**。
 * 本机环境恰好注入了 {@code HTTP_PROXY=http://127.0.0.1:10774}，用 curl 打 127.0.0.1
 * 会返回假 502；这里天然免疫。
 *
 * <p><b>不跟随重定向</b>：状态码要被原样看见，301/302 不能变成 200。
 */
final class ActuatorHttp {

    /** 一次响应。{@code status} 原样保留，body 不做任何解析（断言直接搜字符串）。 */
    record Resp(int status, String body) {

        boolean has(String needle) {
            return body.contains(needle);
        }
    }

    private final String base;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    ActuatorHttp(int port) {
        this.base = "http://127.0.0.1:" + port;
    }

    Resp get(String path) throws Exception {
        return get(path, null);
    }

    Resp get(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .GET()
                .timeout(Duration.ofSeconds(10));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(response.statusCode(), response.body());
    }
}
