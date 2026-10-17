package com.itwangkai.kb.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AiCredential} 的纯单元测试 —— 不启 Spring 容器、不发 HTTP。
 *
 * <p>这个类值得单独测，是因为它只有两条要求，而两条都是"错了不会报错"的那种：
 * ① 空值不许变成空头；② 明文 Key 不许从 {@code toString()} 漏出去。
 * 后者尤其阴 —— 只要哪天有人把本类改成 {@code record}，或给它加上 Lombok 的
 * {@code @Data}，自动生成的 {@code toString()} 就会把 Key 打出来，而
 * <b>所有现有测试都会照常绿</b>（没有一条断言在盯 toString）。
 */
@DisplayName("AiCredential：空的归一化、头只设不发空值、toString 不泄 Key")
class AiCredentialTest {

    /** 够长、形状像真的假 Key。断言用整串比对，所以它会出现在失败信息里 —— 它本来就是假的。 */
    private static final String FAKE_KEY = "sk-credential-test-aaaa-bbbb-1234";

    @Test
    @DisplayName("三个都空 / null / 纯空白 → 归一成 none，且 isEmpty() 为真")
    void blankBecomesNone() {
        assertThat(AiCredential.of(null, null, null)).isSameAs(AiCredential.none());
        assertThat(AiCredential.of("", "", "")).isSameAs(AiCredential.none());
        assertThat(AiCredential.of("   ", "\t", " ")).isSameAs(AiCredential.none());
        assertThat(AiCredential.none().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("★ 只配了地址和模型（本地推理服务不要 Key）也算有凭据，且只发两个头")
    void localInferenceWithoutKeyIsStillUsable() {
        AiCredential credential = AiCredential.of("  ", "http://127.0.0.1:11434/v1", "qwen2.5");

        // 这里刻意不断 isEmpty()==true：kb-ai 的 LlmCredential.configured 只要求
        // base_url + model（vLLM / Ollama 的 OpenAI 兼容口通常不要 Key），
        // Java 侧如果把"没 Key"当成"没凭据"，本地模型这条路会被提前掐死
        assertThat(credential.isEmpty()).isFalse();

        HttpHeaders headers = new HttpHeaders();
        credential.applyTo(headers);

        assertThat(headers.getFirst(AiCredential.HEADER_BASE_URL)).isEqualTo("http://127.0.0.1:11434/v1");
        assertThat(headers.getFirst(AiCredential.HEADER_MODEL)).isEqualTo("qwen2.5");
        assertThat(headers.containsHeader(AiCredential.HEADER_API_KEY))
                .as("没配 Key 就不许发这个头 —— 空值头会被中间的代理记一笔")
                .isFalse();
    }

    @Test
    @DisplayName("★ toString 里没有 Key 的任何片段（连打码值都没有）")
    void toStringNeverLeaksTheKey() {
        AiCredential credential = AiCredential.of(FAKE_KEY, "https://api.example.com/v1", "gpt-4o-mini");
        String rendered = credential.toString();

        assertThat(rendered).as("本类刻意不是 record / 不加 @Data，就是为这一条").doesNotContain(FAKE_KEY);
        // 前 3 位与后 4 位也不给：要认"是哪一把"看 user_ai_config.api_key_hint，那是专门为展示生成的。
        // 用整串的子串去断，比断 "sk-…1234" 更狠 —— 它同时挡住了"改成打码输出"这种退让
        assertThat(rendered).doesNotContain(FAKE_KEY.substring(0, 3)).doesNotContain(FAKE_KEY.substring(FAKE_KEY.length() - 4));
        assertThat(rendered).as("但要看得出'带没带 Key'" ).contains("apiKey=有");
        assertThat(rendered).as("地址与模型不是秘密，它们是排查代传有没有生效最需要的两项")
                .contains("https://api.example.com/v1").contains("gpt-4o-mini");
    }

    @Test
    @DisplayName("applyTo 用 set 而不是 add：同名头不会出现两个值")
    void applyToOverwritesInsteadOfAppending() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(AiCredential.HEADER_MODEL, "stale-model");

        AiCredential.of(FAKE_KEY, "https://api.example.com/v1", "gpt-4o-mini").applyTo(headers);

        assertThat(headers.get(AiCredential.HEADER_MODEL))
                .as("头里出现两个同名值会让'对端取第一个还是最后一个'变成实现细节")
                .containsExactly("gpt-4o-mini");
    }
}
