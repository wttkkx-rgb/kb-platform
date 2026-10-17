package com.itwangkai.kb.ai;

import org.springframework.http.HttpHeaders;
import org.springframework.util.StringUtils;

/**
 * 一次出站调用要带上的<b>该用户的模型凭据</b> —— 待定项 ⑬ 的定案（方案 A：Java 代传）。
 *
 * <h2>为什么是"三个请求头"，而不是塞进请求体</h2>
 * <p>{@code /ai/chat} 的请求体是会被完整记进排查日志的东西（本项目踩过：{@code ChatSseTee}
 * 会把请求体原样打点）。把 Key 放 body 等于把"总有一天会落盘"写进设计。
 * 请求头不进任何 body 快照，{@code kb-ai} 那边也明说了不记这一层（见它
 * {@code app/llm/credentials.py} 的模块注释）。
 *
 * <h2>三个头的名字是跨语言常量，改这里必须两端同步</h2>
 * <p>Python 侧的权威副本在 {@code kb-ai/app/llm/credentials.py} 的
 * {@code API_KEY_HEADER} / {@code BASE_URL_HEADER} / {@code MODEL_HEADER}。
 * <b>写错不会报错</b>：只会安静地退化成"用户没配 Key"，然后拿到 503 ——
 * 排查方向会从"头名字不对"偏到"他是不是真没配"。
 *
 * <h2>没有凭据时<b>一个头都不发</b>，不是发空值</h2>
 * <p>"发三个空头"和"什么都不发"在 {@code kb-ai} 那边走的是不同分支：空值会被
 * {@code from_headers} 判成"没收到凭据"从而回落到系统级配置；但中间任何一层
 * （代理、网关、日志采集）看到三个空头都会记一笔，而"用户没配"这件事本来不需要被记录。
 * 所以 {@link #applyTo} 逐个跳过空值。
 *
 * <h2>明文 Key 只活在这个对象里，且不许有第二条出路</h2>
 * <p>本类<b>刻意不是 record、也不加 Lombok 的 {@code @Data}</b>：
 * {@code record} 自动生成的 {@code toString()} 会把 {@code apiKey} 整个打出来，
 * {@code @Data} 也一样。而这个对象必然会出现在
 * {@code log.debug("调用参数 = {}", ...)}、异常栈、IDE 调试变量里 —— 只要一处漏了，
 * Key 就永久留在磁盘上。所以 {@link #toString()} 显式覆写成"有/无 Key"，
 * <b>一个字符都不给</b>（连打码值都不给：要认"哪一把 Key"请用
 * {@code user_ai_config.api_key_hint}，那份是专门为展示生成的）。
 */
public final class AiCredential {

    /** 三个请求头的名字，与 {@code kb-ai/app/llm/credentials.py} 一一对应。 */
    public static final String HEADER_API_KEY = "X-Ai-Api-Key";
    public static final String HEADER_BASE_URL = "X-Ai-Base-Url";
    public static final String HEADER_MODEL = "X-Ai-Model";

    /**
     * 空凭据：本轮不代传任何东西，由 {@code kb-ai} 用它的系统级配置（{@code KB_AI_LLM_*}）。
     *
     * <p><b>这不等于"问答一定失败"</b>：系统级配了模型就照常答。反过来"用户没配就不许问"
     * 会把这个系统级配置变成死代码，也会让新用户的第一个问题直接被拒。
     * 真两处都没有时，由 {@code kb-ai} 报"没接模型"，Java 侧不预判 —— 预判就得在两处
     * 各维护一套"什么算配好了"，而它们迟早不一致。
     */
    private static final AiCredential NONE = new AiCredential("", "", "");

    private final String apiKey;
    private final String baseUrl;
    private final String model;

    private AiCredential(String apiKey, String baseUrl, String model) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.model = model;
    }

    /** 本轮不代传凭据（用户没配，或这个调用根本不需要模型）。 */
    public static AiCredential none() {
        return NONE;
    }

    /**
     * 规整后构造。{@code null} 一律归一成空串 —— 三个 {@code hasText} 判断写在下游
     * 每一处调用点上，迟早会有一处写成 {@code != null}，于是发出一个空头。
     */
    public static AiCredential of(String apiKey, String baseUrl, String model) {
        String key = trimToEmpty(apiKey);
        String url = trimToEmpty(baseUrl);
        String name = trimToEmpty(model);
        if (key.isEmpty() && url.isEmpty() && name.isEmpty()) {
            return NONE;
        }
        return new AiCredential(key, url, name);
    }

    /** 三个都是空 → 本轮没有可代传的东西。 */
    public boolean isEmpty() {
        return apiKey.isEmpty() && baseUrl.isEmpty() && model.isEmpty();
    }

    /**
     * 把非空的项写进请求头。
     *
     * <p>用 {@code set} 而不是 {@code add}：这是"这一次调用的凭据"，同名头出现两次
     * 只会让对端取到哪个变成实现细节（{@code from_headers} 取第一个，
     * 但代理改写成多个是常事）。{@code set} 让它确定。
     */
    public void applyTo(HttpHeaders headers) {
        if (!apiKey.isEmpty()) {
            headers.set(HEADER_API_KEY, apiKey);
        }
        if (!baseUrl.isEmpty()) {
            headers.set(HEADER_BASE_URL, baseUrl);
        }
        if (!model.isEmpty()) {
            headers.set(HEADER_MODEL, model);
        }
    }

    /**
     * 只能看出"有没有"和"发给谁"，看不出是什么。见类注释最后一段。
     *
     * <p>故意保留 {@code baseUrl} 与 {@code model}：这两个值不是秘密（用户在界面上自己填的、
     * 列表里也直接回显），而它们恰好是排查"代传有没有生效"最需要的两项 ——
     * 真机上出现过 {@code base_url} 少一层 {@code /v1} 的情况，那时能看到完整地址才有用。
     */
    @Override
    public String toString() {
        return "AiCredential(baseUrl=" + (baseUrl.isEmpty() ? "-" : baseUrl)
                + ", model=" + (model.isEmpty() ? "-" : model)
                + ", apiKey=" + (apiKey.isEmpty() ? "无" : "有") + ")";
    }

    private static String trimToEmpty(String raw) {
        return StringUtils.hasText(raw) ? raw.trim() : "";
    }
}
