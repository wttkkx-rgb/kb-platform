package com.itwangkai.kb.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

import java.time.Duration;

/**
 * Java → Python（{@code kb-ai}）出站调用的配置，绑定 {@code kb.ai.*}。
 *
 * <p>注册方式见 {@code config/RestClientConfig} 上的 {@code @EnableConfigurationProperties}。
 * 数值来源是文档 §4.4「跨服务约定」：连接 {@code 3s}、{@code /ai/ingest} 与 {@code /ai/retrieve}
 * 读取 {@code 60s}、{@code /ai/chat}（SSE）读取 {@code 120s}。
 *
 * <p><b>为什么要分成两个读取超时</b>：普通接口是「发出去 → 拿到完整 JSON」，
 * 60 秒还没回说明 Python 那边真的卡住了，早点失败让用户重试更好。
 * 而 SSE 是长连接，两次事件之间可能安静几十秒（正则在生成），
 * 用 60 秒去掐它会把正常的回答拦腰截断 —— 所以单独给一个更宽的 120 秒。
 *
 * <p><b>为什么 {@code baseUrl} 缺失要直接启动失败</b>：这个值一旦写错（比如漏了协议头、
 * 或生产上仍指向本机 {@code 127.0.0.1}），错误会一直藏到"某个用户点了一下问答"才炸，
 * 而且炸出来的是 40002（服务暂不可用），看起来像 Python 挂了 —— 排查方向从一开始就偏了。
 * 启动时就拒绝，代价是新人第一次拉代码要多配一项，收益是这类问题再也不会以"运行时故障"的形式出现。
 *
 * <p><b>与文档的一处偏离（必须知道）</b>：文档 §4.1 写的地址是 {@code http://kb-ai:8000}，
 * 那是 docker-compose 里的容器主机名。本机两个服务都跑在 {@code 127.0.0.1} 上，
 * 所以开发配置里给的是 {@code http://127.0.0.1:8000}。这也是待定项 ⑩（本机没有 Docker 时
 * 回调地址要一个 base）的同一个问题，等 Python 侧起来时一起定。
 */
@Data
@ConfigurationProperties(prefix = "kb.ai")
public class AiProperties {

    /**
     * Python 服务的根地址，例如 {@code http://127.0.0.1:8000}（本机）或 {@code http://kb-ai:8000}（compose）。
     *
     * <p>只写到根，路径（{@code /ai/ingest} 等）写在 {@code AiClient} 里 ——
     * 否则地址会散落在每个调用点上，改一次要满仓库找。
     */
    private String baseUrl;

    /** 建立 TCP 连接的上限（文档 §4.4：3s）。 */
    private Duration connectTimeout = Duration.ofSeconds(3);

    /** {@code /ai/ingest}、{@code /ai/retrieve} 的读取上限（文档 §4.4：60s）。 */
    private Duration readTimeout = Duration.ofSeconds(60);

    /** {@code /ai/chat} 的读取上限（文档 §4.4：SSE 120s）。 */
    private Duration chatReadTimeout = Duration.ofSeconds(120);

    /**
     * 总尝试次数（含第一次），默认 2 = 「只在 Java 侧重试一次」（文档 §4.4）。
     *
     * <p>注意重试的<b>触发条件很窄</b>：只在"连接都没建立起来"这类失败上重试。
     * 读超时**不重试** —— 那是"请求已经被 Python 收下了，只是还没算完"，
     * 重发一次会让同一份文档被投递两次、向量写两遍。判据写在 {@code AiClient} 里。
     */
    private int maxAttempts = 2;

    /**
     * 装配前自检，由 {@code RestClientConfig} 在创建 Bean 时调用。
     *
     * <p>放在这里而不是写成 Bean Validation 注解：报错信息要能直接告诉人"该改哪个配置项"，
     * 而且这几个约束是互相有关系的（超时必须为正、重试次数至少 1），用一行行注解表达反而绕。
     */
    public void validate() {
        if (!StringUtils.hasText(baseUrl)) {
            throw new IllegalStateException(
                    "缺少配置 kb.ai.base-url —— Java 侧要调 Python（kb-ai），必须知道它在哪里。"
                            + "开发环境在 application-dev.yml 里给默认值，"
                            + "可用环境变量 KB__AI__BASE_URL 覆盖。");
        }
        requirePositive(connectTimeout, "kb.ai.connect-timeout");
        requirePositive(readTimeout, "kb.ai.read-timeout");
        requirePositive(chatReadTimeout, "kb.ai.chat-read-timeout");
        if (maxAttempts < 1) {
            throw new IllegalStateException(
                    "配置 kb.ai.max-attempts 必须 ≥ 1（它是总尝试次数，1 表示不重试），当前 = " + maxAttempts);
        }
    }

    private static void requirePositive(Duration value, String key) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalStateException("配置 " + key + " 必须是正数时长，当前 = " + value);
        }
    }
}
