package com.itwangkai.kb.config.properties;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.List;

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

    /** 用户模型地址的管理员白名单；精确匹配协议、主机、端口和路径，空列表拒绝全部。 */
    private List<String> allowedModelBaseUrls = List.of(
            "https://api.deepseek.com/v1",
            "https://api.openai.com/v1",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://api.moonshot.cn/v1",
            "https://open.bigmodel.cn/api/paas/v4",
            "https://api.siliconflow.cn/v1",
            "http://127.0.0.1:11434/v1",
            "http://localhost:11434/v1");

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
     * 加密用户 API Key 用的主密钥，<b>base64 编码的 32 字节</b>（AES-256）。
     *
     * <p>为什么复用 {@code kb.ai.*} 这个前缀而不是另起一个：它保护的正是"AI 凭据"，
     * 而且生命周期一致 —— 换了它，库里所有 {@code user_ai_config.api_key_cipher}
     * 都解不开（表现为"用户明明配了 Key，测试连接却说没配置"）。
     * 放在一起，改配置的人一眼能看见这两件事的耦合。
     *
     * <p><b>生成方式</b>：{@code openssl rand -base64 32}（或任何能产出 32 字节随机数的工具）。
     * 长度不对就启动失败，不做"自动补齐/截断"—— 那会把一个配置事故变成一个静默的弱密钥。
     *
     * <p><b>覆盖方式</b>：{@code set KB__AI__CRYPTO_KEY=<你自己的 base64>}。
     * dev 配置里那个值是公开的开发默认值，仅供本机联调；它保护的是"库被读走时
     * Key 不是明文"，不是"防住有本机读权限的人"（后者能直接读到这个密钥）。
     * 这层防护的边界写在 V5 迁移的注释里，别把它当万无一失。
     *
     * <p>{@code @ToString.Exclude} 不是可有可无的：本类是 {@code @Data}，
     * 生成的 {@code toString()} 会把全部字段打出来。哪天有人写一句
     * {@code log.debug("aiProps={}", aiProperties)} 排查问题，主密钥就进日志了。
     */
    @ToString.Exclude
    private String cryptoKey;

    /**
     * 探测"用户填的 API Key 能不能用"时的读取超时。
     *
     * <p>与上面那两个超时分开，是因为这条链路的对端是**公网的第三方**：
     * 地址不可达时可能要等到 TCP 超时（默认几十秒），用户点了"测试连接"却半分钟没动静
     * 会以为页面卡死。20 秒是"够慢的供应商也能回、但不至于让人怀疑界面挂了"的折中。
     */
    private Duration probeReadTimeout = Duration.ofSeconds(20);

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
        requirePositive(probeReadTimeout, "kb.ai.probe-read-timeout");
        if (maxAttempts < 1) {
            throw new IllegalStateException(
                    "配置 kb.ai.max-attempts 必须 ≥ 1（它是总尝试次数，1 表示不重试），当前 = " + maxAttempts);
        }
        // 主密钥（kb.ai.crypto-key）的校验**刻意不挂在这里**：本方法由 RestClientConfig 调用，
        // 而"调 Python"和"加密用户凭据"是两件互不依赖的事。绑在一起会有一个很难查的副作用 ——
        // 只想测出站超时的装配（ApplicationContextRunner 里只挂 RestClientConfig）也得凭空
        // 配一个 32 字节加密密钥，否则起不来。它跟着真正的使用者走：见 validateCryptoKey()。
    }

    /**
     * 校验加密主密钥：必须存在、必须是合法 base64、解出来必须**正好 32 字节**。
     *
     * <p>缺失就启动失败（与 {@code kb.jwt.secret} / {@code kb.internal.token} 同口径）。
     * 换成"缺失时降级成明文存储"会非常危险：那种降级没有任何外部症状，
     * 只有哪天有人去看库才会发现 Key 是明文。
     *
     * <p><b>为什么是 public 且不被 {@link #validate()} 调用</b>：
     * 唯一的调用方是 {@code ApiKeyCipher} 的构造函数。那个类是 {@code @Component}，
     * 组件扫描一定会创建它，所以"缺密钥 → 起不来"这条性质照样成立，
     * 而且失败点就在真正用它的那个 Bean 上（报错栈指向 ApiKeyCipher，比指向一个通用校验器更好读）。
     * 而 {@link #validate()} 保持只管出站调用相关的四项配置。
     */
    public void validateCryptoKey() {
        if (!StringUtils.hasText(cryptoKey)) {
            throw new IllegalStateException(
                    "缺少配置 kb.ai.crypto-key —— 它用来加密用户的 API Key（AES-256-GCM）。"
                            + "开发环境在 application-dev.yml 里给默认值，"
                            + "可用环境变量 KB__AI__CRYPTO_KEY 覆盖（值 = openssl rand -base64 32）。");
        }
        byte[] raw;
        try {
            raw = java.util.Base64.getDecoder().decode(cryptoKey.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "配置 kb.ai.crypto-key 不是合法的 base64，生成方式：openssl rand -base64 32", e);
        }
        if (raw.length != 32) {
            throw new IllegalStateException(
                    "配置 kb.ai.crypto-key 解出来必须正好 32 字节（AES-256），当前 = " + raw.length
                            + " 字节。生成方式：openssl rand -base64 32");
        }
    }

    private static void requirePositive(Duration value, String key) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalStateException("配置 " + key + " 必须是正数时长，当前 = " + value);
        }
    }
}
