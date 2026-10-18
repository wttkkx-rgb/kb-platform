package com.itwangkai.kb.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * 测试用的 HTTP 桩服务：真起一个监听回环地址的服务器，把收到的请求原样记下来。
 *
 * <p><b>为什么不用 MockWebServer</b>：okhttp 那个 artifact 要新增一个测试依赖（还要跟着它的大版本走，
 * okhttp 5 已把包名换成 {@code mockwebserver3}），而 JDK 自带 {@code com.sun.net.httpserver}
 * 完全够用 —— 本项目需要的能力只有四样：记请求、指定响应、延迟响应、发 SSE 文本。
 * 少一个依赖也少一处将来要维护的东西。
 *
 * <p><b>为什么必须是"真服务器"而不能是 mock 的 RestClient</b>：本层要验的东西恰好都在
 * HTTP 客户端内部 —— 头有没有真的发出去、超时到底有没有生效、流式响应体有没有被缓冲。
 * mock 掉客户端就等于把要测的那一层换成替身，断言会变成在测替身自己的行为
 * （这个教训在 {@code LESSONS.md} 第 27 条有记录：替身覆写一半 = 假绿）。
 *
 * <p>线程池是 4 个守护线程：延迟响应会占住一个线程，重试用例要能同时看到两次请求。
 */
public final class StubHttpServer implements AutoCloseable {

    /** 收到的一次请求。headers 的键按原样保留，比对时大小写不敏感（见 {@link #header(String)}）。 */
    public record Request(String method, String path, Map<String, String> headers, String body) {

        public String header(String name) {
            return headers.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElse(null);
        }
    }

    /**
     * 一次响应。{@code delayMillis > 0} 表示<b>先等再发响应头</b> ——
     * 这样能稳定触发客户端的读取超时（等到响应头才算"收到响应"）。
     */
    public record Answer(int status, String contentType, String body, long delayMillis) {

        public static Answer json(String body) {
            return new Answer(200, "application/json;charset=UTF-8", body, 0L);
        }

        public static Answer text(String body) {
            return new Answer(200, "text/plain;charset=UTF-8", body, 0L);
        }

        public static Answer sse(String body) {
            return new Answer(200, "text/event-stream;charset=UTF-8", body, 0L);
        }

        public static Answer status(int status) {
            return new Answer(status, "text/plain;charset=UTF-8", "", 0L);
        }

        public Answer delayed(long millis) {
            return new Answer(status, contentType, body, millis);
        }
    }

    private final HttpServer server;
    private final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
    private final Function<Request, Answer> responder;

    private StubHttpServer(HttpServer server, Function<Request, Answer> responder) {
        this.server = server;
        this.responder = responder;
    }

    /** 起一个桩，端口由系统分配（避免和本机其它服务撞车）。 */
    public static StubHttpServer start(Function<Request, Answer> responder) throws IOException {
        return start(responder, 0);
    }

    public static StubHttpServer start(Function<Request, Answer> responder, int preferredPort) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", preferredPort), 0);
        server.setExecutor(Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "stub-http");
            thread.setDaemon(true);
            return thread;
        }));
        StubHttpServer stub = new StubHttpServer(server, responder);
        server.createContext("/", stub::handle);
        server.start();
        return stub;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public List<Request> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    public int requestCount() {
        return requests.size();
    }

    public Request lastRequest() {
        synchronized (requests) {
            return requests.isEmpty() ? null : requests.get(requests.size() - 1);
        }
    }

    /**
     * 清空已记录的请求。
     *
     * <p>给"每个用例都要断言'这次只发了一次'"的场景用：{@code requestCount()} 是<b>累积</b>的，
     * 而同一个桩是 {@code static} 的（整个测试类共用一个），不清的话第二个用例看到的
     * 计数里还含着第一个用例的请求 —— 断言会写成一堆"基数 + 1"的减法规避，
     * 那种写法在用例顺序变化时很容易错。
     */
    public void clearRequests() {
        synchronized (requests) {
            requests.clear();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] rawBody = exchange.getRequestBody().readAllBytes();
        Map<String, String> headers = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((name, values) ->
                headers.put(name, values.isEmpty() ? "" : String.join(",", values)));

        Request request = new Request(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                headers,
                new String(rawBody, StandardCharsets.UTF_8));
        requests.add(request);

        Answer answer = responder.apply(request);
        if (answer.delayMillis() > 0) {
            try {
                Thread.sleep(answer.delayMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        byte[] payload = answer.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", answer.contentType());
        // 空响应体要给 -1：给 0 会被当作 chunked 传输，客户端会一直等结束标记
        exchange.sendResponseHeaders(answer.status(), payload.length == 0 ? -1 : payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }
}
