package com.itwangkai.kb.modules.aiconfig;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.config.properties.AiProperties;
import com.itwangkai.kb.modules.aiconfig.probe.AiEndpointProbe;
import com.itwangkai.kb.support.StubHttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.*;

class AiEndpointSsrfTest {
    @Test
    void unapprovedLoopbackPortIsRejectedBeforeAnyHttpRequest() throws Exception {
        try (StubHttpServer stub = StubHttpServer.start(r -> StubHttpServer.Answer.json("{\"data\":[]}"))) {
            AiEndpointProbe probe = new AiEndpointProbe(new AiProperties(), new ObjectMapper());
            assertThatThrownBy(() -> probe.listModels(stub.baseUrl(), "test-key"))
                    .isInstanceOf(BizException.class).hasMessageContaining("管理员");
            assertThat(stub.requestCount()).isZero();
        }
    }
    @Test
    void administratorApprovedStubIsCalledWithExactModelsPath() throws Exception {
        try (StubHttpServer stub = StubHttpServer.start(r -> StubHttpServer.Answer.json("{\"data\":[{\"id\":\"local-model\"}]}"))) {
            AiProperties properties = new AiProperties();
            properties.setAllowedModelBaseUrls(java.util.List.of(stub.baseUrl() + "/v1"));
            AiEndpointProbe probe = new AiEndpointProbe(properties, new ObjectMapper());
            assertThat(probe.listModels(stub.baseUrl() + "/v1/", "test-key").models()).containsExactly("local-model");
            assertThat(stub.requestCount()).isEqualTo(1);
            assertThat(stub.lastRequest().path()).isEqualTo("/v1/models");
            assertThat(stub.lastRequest().header("Authorization")).isEqualTo("Bearer test-key");
        }
    }
}
