package com.itwangkai.kb.modules.aiconfig;

import com.itwangkai.kb.ai.AiCredential;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.config.properties.AiProperties;
import com.itwangkai.kb.modules.aiconfig.crypto.ApiKeyCipher;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigSaveReq;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigTestReq;
import com.itwangkai.kb.modules.aiconfig.entity.PlatformAiConfig;
import com.itwangkai.kb.modules.aiconfig.mapper.PlatformAiConfigMapper;
import com.itwangkai.kb.modules.aiconfig.policy.AiEndpointPolicy;
import com.itwangkai.kb.modules.aiconfig.probe.AiEndpointProbe;
import com.itwangkai.kb.modules.aiconfig.service.impl.PlatformAiConfigServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlatformAiConfigSsrfTest {
    private final PlatformAiConfigMapper mapper = mock(PlatformAiConfigMapper.class);
    private final AiEndpointProbe probe = mock(AiEndpointProbe.class);
    private final PlatformAiConfigServiceImpl service = new PlatformAiConfigServiceImpl(
            mapper, mock(ApiKeyCipher.class), probe, new AiEndpointPolicy(new AiProperties()));

    @BeforeEach
    void adminContext() {
        UserContext.set(new LoginUser(1L, "admin", "admin", 1L, List.of("KB_ADMIN")));
    }

    @AfterEach
    void cleanup() { UserContext.clear(); }

    @Test
    void rejectsUnapprovedUrlBeforeSaving() {
        AiConfigSaveReq req = new AiConfigSaveReq();
        req.setProvider("custom");
        req.setBaseUrl("http://169.254.169.254/latest/meta-data");
        req.setChatModel("model");
        assertThatThrownBy(() -> service.save(req)).isInstanceOf(BizException.class).hasMessageContaining("管理员");
        verifyNoInteractions(mapper);
    }

    @Test
    void persistedUrlIsCheckedBeforeCredentialCanReachChat() {
        stored("http://127.0.0.1:8080/internal");
        assertThatThrownBy(service::credential).isInstanceOf(BizException.class).hasMessageContaining("管理员");
    }

    @Test
    void persistedUrlIsCheckedBeforeProbeIncludingWhenProbeIsMocked() {
        stored("http://127.0.0.1:8080/internal");
        AiConfigTestReq req = new AiConfigTestReq();
        req.setApiKey("test-key");
        assertThatThrownBy(() -> service.test(req)).isInstanceOf(BizException.class).hasMessageContaining("管理员");
        verifyNoInteractions(probe);
    }

    @Test
    void localOllamaCredentialWithoutKeyRemainsUsable() {
        stored("http://127.0.0.1:11434/v1");
        HttpHeaders headers = new HttpHeaders();
        service.credential().applyTo(headers);
        assertThat(headers.getFirst(AiCredential.HEADER_BASE_URL)).isEqualTo("http://127.0.0.1:11434/v1");
        assertThat(headers.getFirst(AiCredential.HEADER_API_KEY)).isNull();
    }

    private void stored(String url) {
        PlatformAiConfig row = new PlatformAiConfig();
        row.setProvider("custom");
        row.setBaseUrl(url);
        row.setChatModel("qwen");
        when(mapper.selectById(1L)).thenReturn(row);
    }
}
