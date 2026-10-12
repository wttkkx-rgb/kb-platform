package com.itwangkai.kb.security;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * 测试用的极简 HTTP 客户端：打真实起来的容器，断言状态码与响应体原文。
 *
 * <p><b>为什么不用 {@code TestRestTemplate}</b>：这里要断言的正是状态码本身（401 / 403 / 400），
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
public final class TestHttp {

    /** 一次响应。{@code status} 原样保留，body 不做任何解析（断言直接搜字符串）。 */
    public record Resp(int status, String body) {

        public boolean has(String needle) {
            return body.contains(needle);
        }
    }

    private final String base;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public TestHttp(int port) {
        this.base = "http://127.0.0.1:" + port;
    }

    public Resp get(String path) throws Exception {
        return get(path, null);
    }

    public Resp get(String path, String token) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path)).GET(), token, Map.of());
    }

    /**
     * @param headers 额外请求头。登录限流的用例靠它给每次调用安排独立的 {@code X-Real-IP}，
     *                这样"IP 维度"的断言之间不会互相污染计数
     *                （后端只在"对端是回环"时才采信这个头，测试正是从回环发起的）
     */
    public Resp postJson(String path, String json, Map<String, String> headers) throws Exception {
        return json("POST", path, json, null, headers);
    }

    /** 带登录态发 JSON。改密这类接口既要 token 又要请求体。 */
    public Resp putJson(String path, String json, String token) throws Exception {
        return json("PUT", path, json, token, Map.of());
    }

    /**
     * 带登录态 + 自定义请求头发 JSON。
     *
     * <p>不做成 {@code postJson(path, json, token)} 那种三参重载：那会与
     * {@code postJson(path, json, Map)} 形成歧义 —— 传 {@code postJson(p, j, null)} 时
     * 编译器分不清是 token 还是 headers，得强转才能过。多一个参数没有这个问题。
     */
    public Resp postJson(String path, String json, String token, Map<String, String> headers) throws Exception {
        return json("POST", path, json, token, headers);
    }

    /**
     * 带登录态发 DELETE。
     *
     * <p>{@code path} 里要自己带 query（例如 {@code /api/kb/9002?force=true}），
     * 这里不解析也不转义 —— 测试里都是写死的小 id 与布尔值。
     */
    public Resp delete(String path, String token) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path)).DELETE(), token, Map.of());
    }

    private Resp json(String method, String path, String json, String token,
                      Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json));
        return send(builder, token, headers);
    }

    private Resp send(HttpRequest.Builder builder, String token, Map<String, String> headers) throws Exception {
        builder.timeout(Duration.ofSeconds(10));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        headers.forEach(builder::header);

        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(response.statusCode(), response.body());
    }
}
