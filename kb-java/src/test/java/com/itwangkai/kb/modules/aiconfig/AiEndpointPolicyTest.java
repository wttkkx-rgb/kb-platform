package com.itwangkai.kb.modules.aiconfig;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.config.properties.AiProperties;
import com.itwangkai.kb.modules.aiconfig.policy.AiEndpointPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class AiEndpointPolicyTest {
    private final AiEndpointPolicy policy = new AiEndpointPolicy(new AiProperties());

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:11434/v1", "http://localhost:11434/v1",
            "https://api.deepseek.com/v1", "https://api.openai.com/v1",
            "https://dashscope.aliyuncs.com/compatible-mode/v1", "https://api.moonshot.cn/v1",
            "https://open.bigmodel.cn/api/paas/v4", "https://api.siliconflow.cn/v1"})
    void approvedDefaultsRemainAvailable(String url) {
        assertThat(policy.normalizeAndValidate(" " + url + "/// ")).isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://169.254.169.254/latest/meta-data", "http://10.0.0.1/v1",
            "http://172.16.0.1/v1", "http://192.168.1.1/v1", "http://[::1]:8080/v1",
            "http://localhost:8080/v1", "http://127.0.0.1:11434/api", "http://127.0.0.1:11434",
            "http://127.1:11434/v1", "http://2130706433:11434/v1", "http://127.0.0.1:011434/v1",
            "https://api.openai.com.evil.example/v1", "https://api.openai.com@127.0.0.1/v1",
            "https://user:pass@api.openai.com/v1", "https://api.openai.com/v1?target=localhost",
            "https://api.openai.com/v1?", "https://api.openai.com/v1#", "https://api.openai.com/v1#x",
            "https://api.openai.com/other/../v1", "https://api.openai.com/%76%31",
            "https://api.openai.com//v1", "https://api.openai.com/v1/..", "https://api.openai.com:443/v1",
            "https://api.openai.com./v1", "https://api.openai.com/v1\\foo", "https://",
            "file:///etc/passwd", "https://unapproved.example/v1", "https://api.openai.com/v1\r\nX-Other:x"})
    void rejectsUnapprovedOrAmbiguousTargets(String url) {
        assertThatThrownBy(() -> policy.normalizeAndValidate(url)).isInstanceOf(BizException.class);
    }

    @Test void administratorCanApproveExactGatewayAndReplaceDefaults() {
        AiProperties properties = new AiProperties();
        properties.setAllowedModelBaseUrls(List.of("https://gateway.example:8443/llm/v1"));
        AiEndpointPolicy custom = new AiEndpointPolicy(properties);
        assertThat(custom.normalizeAndValidate("https://gateway.example:8443/llm/v1/")).isEqualTo("https://gateway.example:8443/llm/v1");
        for (String url : List.of("https://gateway.example:8444/llm/v1", "https://gateway.example:8443/other", "https://api.openai.com/v1")) {
            assertThatThrownBy(() -> custom.normalizeAndValidate(url)).isInstanceOf(BizException.class);
        }
    }

    @Test void emptyAllowlistRejectsAllAndInvalidAdminConfigFailsFast() {
        AiProperties properties = new AiProperties(); properties.setAllowedModelBaseUrls(List.of());
        assertThatThrownBy(() -> new AiEndpointPolicy(properties).normalizeAndValidate("https://api.openai.com/v1"))
                .isInstanceOf(BizException.class);
        properties.setAllowedModelBaseUrls(List.of("https://gateway.example/v1?x=y"));
        assertThatThrownBy(() -> new AiEndpointPolicy(properties)).isInstanceOf(IllegalStateException.class);
    }

    @Test void allowlistBindsThroughSpringConfiguration() {
        AiProperties properties = Binder.get(new MockEnvironment()
                .withProperty("kb.ai.allowed-model-base-urls[0]", "http://gateway:11434/v1"))
                .bind("kb.ai", AiProperties.class).get();
        assertThat(new AiEndpointPolicy(properties).normalizeAndValidate("http://gateway:11434/v1"))
                .isEqualTo("http://gateway:11434/v1");
    }
}
