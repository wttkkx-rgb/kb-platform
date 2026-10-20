package com.itwangkai.kb.security;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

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

    /**
     * 一次响应。{@code status} 原样保留，body 不做任何解析（断言直接搜字符串）。
     *
     * <p>{@code headers} 是 2026-10-15 加的，为了 {@code GET /api/doc/{id}/status} 那两条
     * ETag / 304 断言 —— 那两条**必须**能看到服务端真的发了个 {@code ETag} 回来：
     * 只断言"304 分支能命中"的话，一个把 ETag 算错、却恰好和请求头对上的实现也会通过。
     */
    public record Resp(int status, String body, Map<String, String> headers) {

        public boolean has(String needle) {
            return body.contains(needle);
        }

        /**
         * 取响应头（大小写不敏感，取第一个值）。
         *
         * <p>不直接用 {@code headers.get("ETag")}：JDK 的 {@code HttpHeaders#map()} 把键
         * 统一成小写，照 HTTP 的写法去取会拿到 null。这里大小写不敏感地扫一遍，
         * 免得每个调用方都要自己记住"要写小写"。
         */
        public String header(String name) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue();
                }
            }
            return null;
        }
    }

    /**
     * 二进制响应（下载用）。与 {@link Resp} 的区别只在 body 是原始字节。
     *
     * <p>{@code body} 是数组，{@code record} 自动生成的 {@code equals} 对它比的是引用 ——
     * 断言时要自己用 {@code assertThat(resp.body()).isEqualTo(expectedBytes)}
     * （AssertJ 对 {@code byte[]} 有专门的重载，比的是内容）。别指望 record 的 equals。
     */
    public record BinaryResp(int status, byte[] body, Map<String, String> headers) {

        public String header(String name) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue();
                }
            }
            return null;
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
        return get(path, token, Map.of());
    }

    /**
     * 带登录态 + 自定义请求头发 GET。
     *
     * <p>用来发条件请求（{@code If-None-Match}）验 304：那条判断只有在**客户端主动带上
     * 校验器**时才会被触发，普通 GET 永远走不到。
     */
    public Resp get(String path, String token, Map<String, String> headers) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path)).GET(), token, headers);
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

    /**
     * 带登录态发**裸字节** PUT（§3.5.3 分片上传用）。
     *
     * <p>不是 multipart、也不是 JSON：一个分片就是一段字节，服务端直接读
     * {@code HttpServletRequest#getInputStream()}。所以这里必须显式给
     * {@code Content-Type: application/octet-stream} —— Controller 上的
     * {@code consumes} 就是它，少了这个头会得到 415，而 415 看起来像"接口不存在"。
     *
     * <p>{@code ofByteArray} 会自动带上 {@code Content-Length}：服务端拿这个头做
     * "客户端声称的长度"的校验（与实际的 {@code fileSize} 算出来的该片大小比对），
     * 所以测试必须让它自然带上，不能改成 chunked。
     */
    public Resp putBytes(String path, String token, byte[] content) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(content));
        return send(builder, token, Map.of());
    }

    /**
     * 带登录态发 {@code multipart/form-data}（§3.5.1 上传用）。
     *
     * <p><b>手拼 body 而不是找一个 multipart 客户端</b>：JDK 的 {@code HttpClient} 没有
     * multipart 支持，而引一个库进来只为测试发一次表单不值。手拼的规矩只有三条
     * （每段以 {@code --boundary} 起、头与体之间空一行、结尾 {@code --boundary--}），
     * 而这三条恰好也是"服务端解析器最容易出错的地方"—— 拼对了它才能跑通，
     * 所以这个方法的正确性本身也被上传用例覆盖着。
     *
     * <p><b>文件内容用 {@code application/octet-stream}</b>，不用按后缀猜 MIME：
     * 服务端不该依赖这个头（它按后缀判类型），给一个"中性的"值反而能测出
     * "有没有偷偷拿 Content-Type 当类型判据"。
     *
     * @param fields    普通文本字段，按插入顺序写进 body
     * @param fileField 文件字段名（服务端要求的 {@code file}）
     * @param fileName  客户端文件名。要含后缀 —— 服务端就是靠它判类型的
     * @param content   文件内容
     */
    public Resp postMultipart(String path, String token, Map<String, String> fields,
                              String fileField, String fileName, byte[] content) throws Exception {
        String boundary = "----kbtest" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Map.Entry<String, String> field : fields.entrySet()) {
            writeUtf8(body, "--" + boundary + "\r\n");
            writeUtf8(body, "Content-Disposition: form-data; name=\"" + field.getKey() + "\"\r\n\r\n");
            writeUtf8(body, field.getValue());
            writeUtf8(body, "\r\n");
        }
        writeUtf8(body, "--" + boundary + "\r\n");
        // filename 直接写 UTF-8 字节（浏览器就是这么发的）。中文名能不能被正确解码
        // 取决于服务端 multipart 解析器的编码口径，这里不去替它决定。
        writeUtf8(body, "Content-Disposition: form-data; name=\"" + fileField
                + "\"; filename=\"" + fileName + "\"\r\n");
        writeUtf8(body, "Content-Type: application/octet-stream\r\n\r\n");
        body.write(content);
        writeUtf8(body, "\r\n");
        writeUtf8(body, "--" + boundary + "--\r\n");

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
        return send(builder, token, Map.of());
    }

    /**
     * 带登录态下载二进制内容。
     *
     * <p><b>不能复用 {@link #get}</b>：那个用 {@code BodyHandlers.ofString()}，
     * 会按响应头里的 charset 把字节解成字符串 —— 对着 PDF 这类二进制内容，
     * 断言"下载下来的内容与上传的字节一致"就永远成立不了（两边都被替换字符搞坏了）。
     * 要验字节，就得拿字节。
     */
    public BinaryResp getBinary(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .GET()
                .timeout(Duration.ofSeconds(10));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        HttpResponse<byte[]> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        return new BinaryResp(response.statusCode(), response.body(), firstValues(response));
    }

    private static void writeUtf8(ByteArrayOutputStream sink, String text) throws java.io.IOException {
        sink.write(text.getBytes(StandardCharsets.UTF_8));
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
        return new Resp(response.statusCode(), response.body(), firstValues(response));
    }

    /**
     * 把 JDK 的 {@code HttpHeaders} 拍平成"单值 Map"。
     *
     * <p>测试只关心第一个值（{@code ETag} / {@code Cache-Control} 都是单值头），
     * 多值的场景（{@code Set-Cookie}）这套断言里用不到。
     * 键保留服务端发来的原样大小写，取值时由 {@link Resp#header} 做大小写不敏感匹配。
     */
    private static <T> Map<String, String> firstValues(HttpResponse<T> response) {
        Map<String, String> flat = new LinkedHashMap<>();
        response.headers().map().forEach((name, values) -> {
            if (!values.isEmpty()) {
                flat.put(name, values.get(0));
            }
        });
        return flat;
    }
}
