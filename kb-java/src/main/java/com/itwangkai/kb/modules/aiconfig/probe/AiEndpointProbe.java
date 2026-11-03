package com.itwangkai.kb.modules.aiconfig.probe;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.AiProperties;
import lombok.extern.slf4j.Slf4j;
import com.itwangkai.kb.modules.aiconfig.policy.AiEndpointPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 「测试连接」真正干活的地方：拿用户给的 baseUrl + API Key 打一次上游的 {@code GET /models}，
 * 顺便把可用模型列表带回来。
 *
 * <h2>为什么是 /models 而不是发一次对话请求</h2>
 * <p>{@code GET /models} 是 OpenAI 兼容接口里唯一"只验证凭据、不产生推理"的端点：
 * 它走的是鉴权，不消耗 token、不计费、没有副作用，而且返回的东西正好是用户下一步要选的模型清单。
 * 发一次 {@code /chat/completions}（哪怕 {@code max_tokens=1}）也能验凭据，但会
 * ① 真的产生费用 ② 在供应商那边留下一堆"ping"的调用记录 ③ 需要挑一个模型来发 ——
 * 而用户点这个按钮时，恰恰就是不知道模型名才来试的。**用 /models 是唯一一个不需要
 * "先知道答案才能问问题"的验法。**
 *
 * <h2>为什么不复用 {@code aiRestClient}（RestClientConfig 里那两个 Bean）</h2>
 * <p>那两个 Bean 绑死了 {@code kb.ai.base-url}（即 kb-ai 服务），而这里的目标地址是
 * **管理员白名单中的模型供应商**。共用会让"探测地址"变成"改 kb.ai 配置"，两件事的语义完全不同。
 * 所以这里自带一个 {@link HttpClient}，超时也单独一套（{@code kb.ai.probe-read-timeout}）。
 *
 * <h2>明文 API Key 只在这里被使用一次</h2>
 * <p>调用方解密后传进来，本类只把它放进 {@code Authorization} 头，<b>不记日志、
 * 不进异常消息</b>。唯一一处会间接带出它的地方是供应商自己的错误文案
 * （OpenAI 会回 "Incorrect API key provided: sk-...XYZ"），所以下面有一道
 * {@link #sanitize} 把响应里的明文 Key 替换成打码形式再往外抛。
 */
@Slf4j
@Component
public class AiEndpointProbe {

    /** 连不上的目标等它 5 秒就够了 —— 真连不上再等也不会通，用户还盯着按钮。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /** 上游错误文案最多带 200 字符出去，避免把整个 HTML 错误页塞进响应体。 */
    private static final int MAX_UPSTREAM_TEXT = 200;

    /** 跳转目标的回显上限。 */
    private static final int MAX_LOCATION_TEXT = 200;

    private final AiEndpointPolicy endpointPolicy;
    private final HttpClient httpClient;
    private final Duration readTimeout;
    private final ObjectMapper objectMapper;

    public AiEndpointProbe(AiProperties aiProperties, ObjectMapper objectMapper) {
        this(aiProperties, objectMapper, new AiEndpointPolicy(aiProperties));
    }

    @Autowired
    public AiEndpointProbe(AiProperties aiProperties, ObjectMapper objectMapper, AiEndpointPolicy endpointPolicy) {
        this.endpointPolicy = endpointPolicy;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                // 【刻意不跟随重定向】两种考虑：
                //  1) 安全：跟随重定向会把 Authorization 头带到另一个主机上去
                //     （JDK 的 HttpClient 不会替你剥掉它）。用户填错地址是常事，
                //     顺手把 Key 送给一个意料之外的域名，代价远大于多提示一句。
                //  2) 可诊断：http → https 的跳转很常见，直接告诉用户"请填最终地址"
                //     比悄悄跟过去、然后一切正常要好 —— 后者会让他一直用着一个会跳转的地址。
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.readTimeout = aiProperties.getProbeReadTimeout();
        this.objectMapper = objectMapper;
    }

    /**
     * 探测凭据并列出可用模型。
     *
     * @param baseUrl 已由服务层规整（去尾斜杠、校验过 scheme）的根地址
     * @param apiKey  明文 Key，仅用于本方法内的请求头
     * @return 成功时的模型列表与人话结论；**失败一律抛 {@link BizException}**
     */
    public ProbeResult listModels(String baseUrl, String apiKey) {
        URI uri = URI.create(endpointPolicy.normalizeAndValidate(baseUrl) + "/models");

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(readTimeout)
                .header("Accept", "application/json");
        // Ollama / vLLM 可免密，不发送空 Bearer 头。
        if (StringUtils.hasText(apiKey)) builder.header("Authorization", "Bearer " + apiKey);
        HttpRequest request = builder.GET().build();

        long startedAt = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new BizException(ResultCode.AI_TIMEOUT,
                    "探测超时（" + readTimeout.toSeconds() + " 秒）：" + uri.getHost()
                            + " 没有在时限内响应，请确认地址与网络");
        } catch (ConnectException e) {
            throw new BizException(ResultCode.AI_UNAVAILABLE,
                    "连不上 " + uri.getHost() + ":" + defaultPort(uri) + "，请确认 baseUrl 是否正确");
        } catch (IOException e) {
            // 中途断连、DNS 解析失败、TLS 握手失败都落这里。
            // 消息里只带 host 与异常类型，**不带 apiKey、不带完整 URI**（URI 上可能有查询串）。
            throw new BizException(ResultCode.AI_UNAVAILABLE,
                    "无法访问 " + uri.getHost() + "：" + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(ResultCode.AI_UNAVAILABLE, "探测被中断，请重试");
        }
        long latencyMs = Math.round((System.nanoTime() - startedAt) / 1_000_000.0);

        int status = response.statusCode();
        String body = response.body() == null ? "" : response.body();

        if (status >= 300 && status < 400) {
            // 见构造器里"不跟随重定向"的说明：这里要把跳转目标说清楚，
            // 否则用户只会看到一句"没有模型列表接口"，然后一直以为是 Key 的问题。
            String location = response.headers().firstValue("Location").orElse("（未提供 Location）");
            throw new BizException(ResultCode.AI_MODEL_LIST_UNSUPPORTED,
                    "该地址返回了 " + status + " 跳转，请直接填写最终地址（跳转到 "
                            + truncate(location, MAX_LOCATION_TEXT) + "）");
        }
        if (status == 401 || status == 403) {
            // 供应商的原文常常直接说明是哪种问题（过期 / 未开通 / 没这个模型端点的权限），
            // 比我们猜一句"凭据无效"有用得多。sanitize 会把里面可能出现的明文 Key 打掉。
            throw new BizException(ResultCode.AI_CREDENTIAL_INVALID,
                    "上游拒绝（HTTP " + status + "）：" + safeUpstreamText(body, apiKey));
        }
        if (status == 404 || status == 405) {
            throw new BizException(ResultCode.AI_MODEL_LIST_UNSUPPORTED,
                    "上游没有 /models 端点（HTTP " + status + "）："
                            + "请检查 baseUrl 是否少写或多写了版本段（如 /v1）");
        }
        if (status == 429) {
            throw new BizException(ResultCode.AI_UNAVAILABLE,
                    "上游限流（HTTP 429）：" + safeUpstreamText(body, apiKey) + "，请稍后重试");
        }
        if (status < 200 || status >= 300) {
            throw new BizException(ResultCode.AI_UNAVAILABLE,
                    "上游返回 HTTP " + status + "：" + safeUpstreamText(body, apiKey));
        }

        List<String> models = extractModelIds(body);
        String message = models.isEmpty()
                ? "连接成功（HTTP 200），但响应里没有模型列表 —— 可能是不支持 /models 的代理网关，请手动填写模型名"
                : "连接成功，取到 " + models.size() + " 个可用模型";
        log.info("探测 AI 凭据成功 host={} status={} 模型数={} 耗时={}ms",
                uri.getHost(), status, models.size(), latencyMs);
        return new ProbeResult(models, message, latencyMs);
    }

    /**
     * 从 OpenAI 风格的 {@code {"data":[{"id":"gpt-4o-mini"},...]}} 里取 id 列表。
     *
     * <p>宽容解析：结构对不上就返回空列表，让调用方走"连上了但拿不到清单"那条路，
     * <b>不抛异常</b> —— 因为 HTTP 200 已经证明凭据是对的，这时候因为解析不出模型名就报失败，
     * 会把一个"能用"的配置说成"不能用"。
     *
     * <p>用 {@link LinkedHashSet} 去重同时保序：上游偶尔会把同一个模型列两遍
     * （不同权限口径合并时会发生），下拉框里出现重复项很扎眼。
     */
    private List<String> extractModelIds(String body) {
        Set<String> ids = new LinkedHashSet<>();
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode data = root.path("data");
            if (data.isArray()) {
                for (JsonNode item : data) {
                    String id = item.path("id").asString(null);
                    if (StringUtils.hasText(id)) {
                        ids.add(id);
                    }
                }
            }
        } catch (RuntimeException e) {
            // Jackson 3 的读写异常都是 RuntimeException，这里一并当"不是标准 JSON"处理。
            log.debug("解析 /models 响应失败，按空列表处理：{}", e.getClass().getSimpleName());
        }
        return new ArrayList<>(ids);
    }

    /**
     * 取上游错误文案里对人有用的一句话：优先 {@code error.message}，否则截断原始 body。
     *
     * <p>**先 sanitize 再返回** —— 见类注释。
     */
    private String safeUpstreamText(String body, String apiKey) {
        if (!StringUtils.hasText(body)) {
            return "（上游未返回内容）";
        }
        String text = null;
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode message = root.path("error").path("message");
            if (message.isString()) {
                text = message.asString();
            }
        } catch (RuntimeException ignored) {
            // 不是 JSON（HTML 错误页 / 纯文本）就走下面的原样截断
        }
        if (!StringUtils.hasText(text)) {
            text = body;
        }
        return truncate(sanitize(text.trim(), apiKey), MAX_UPSTREAM_TEXT);
    }

    /**
     * 把文本里出现的明文 API Key 换成打码形式。
     *
     * <p>为什么需要这一步：<b>有些供应商会在错误文案里回显 Key 的前缀与后缀</b>
     * （OpenAI 的经典文案是 {@code Incorrect API key provided: sk-...XYZ}）。
     * 我们要把这句原文转给用户（对他有用），但转出去之前必须确保
     * "响应体里出现过的 Key 片段"不会因为这句原文而变成完整明文。
     * 用户自己当然有那把 Key，风险不大；真正的风险是这段响应会进前端日志、
     * 会被截图贴到群里 —— 多一道替换几乎零成本。
     */
    private static String sanitize(String text, String apiKey) {
        if (!StringUtils.hasText(text) || !StringUtils.hasText(apiKey)) {
            return text;
        }
        String key = apiKey.trim();
        if (key.length() < 8) {
            // 短到没有前缀可言，直接整串盖掉（用户不该有这种 Key，但别让它漏出去）
            return text.replace(key, "****");
        }
        String masked = key.substring(0, 3) + "****" + key.substring(key.length() - 4);
        return text.replace(key, masked);
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static int defaultPort(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /**
     * 探测结果。
     *
     * @param models    模型 id 列表（可能为空，不会是 null）
     * @param message   人话结论，直接给用户看
     * @param latencyMs 上游实际耗时
     */
    public record ProbeResult(List<String> models, String message, long latencyMs) {
    }
}
