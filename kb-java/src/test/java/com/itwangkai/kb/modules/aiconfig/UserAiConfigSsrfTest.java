package com.itwangkai.kb.modules.aiconfig;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.modules.aiconfig.crypto.ApiKeyCipher;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigSaveReq;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigTestReq;
import com.itwangkai.kb.modules.aiconfig.entity.UserAiConfig;
import com.itwangkai.kb.modules.aiconfig.mapper.UserAiConfigMapper;
import com.itwangkai.kb.modules.aiconfig.probe.AiEndpointProbe;
import com.itwangkai.kb.modules.aiconfig.service.impl.UserAiConfigServiceImpl;
import org.junit.jupiter.api.*;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserAiConfigSsrfTest {
    private final UserAiConfigMapper mapper = mock(UserAiConfigMapper.class);
    private final AiEndpointProbe probe = mock(AiEndpointProbe.class);
    private final UserAiConfigServiceImpl service = new UserAiConfigServiceImpl(mapper, mock(ApiKeyCipher.class), probe, new com.itwangkai.kb.modules.aiconfig.policy.AiEndpointPolicy(new com.itwangkai.kb.config.properties.AiProperties()));

    @BeforeEach void login() { UserContext.set(new LoginUser(1L, "user", "user", 1L, List.of("USER"))); }
    @AfterEach void cleanup() { UserContext.clear(); }

    @Test void rejectsUnapprovedUrlBeforeSaving() {
        AiConfigSaveReq req = new AiConfigSaveReq();
        req.setProvider("custom"); req.setBaseUrl("http://169.254.169.254/latest/meta-data");
        assertThatThrownBy(() -> service.save(req)).isInstanceOf(BizException.class).hasMessageContaining("管理员");
        verifyNoInteractions(mapper);
    }

    @Test void persistedUrlIsCheckedBeforeCredentialCanReachChat() {
        stored("http://127.0.0.1:8080/internal");
        assertThatThrownBy(service::credential).isInstanceOf(BizException.class).hasMessageContaining("管理员");
    }

    @Test void persistedUrlIsCheckedBeforeProbeIncludingWhenProbeIsMocked() {
        stored("http://127.0.0.1:8080/internal");
        AiConfigTestReq req = new AiConfigTestReq(); req.setApiKey("test-key");
        assertThatThrownBy(() -> service.test(req)).isInstanceOf(BizException.class).hasMessageContaining("管理员");
        verifyNoInteractions(probe);
    }

    @Test void localOllamaCredentialWithoutKeyRemainsUsable() {
        stored("http://127.0.0.1:11434/v1");
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders(); service.credential().applyTo(headers); assertThat(headers.getFirst(com.itwangkai.kb.ai.AiCredential.HEADER_BASE_URL)).isEqualTo("http://127.0.0.1:11434/v1");
    }

    private void stored(String url) {
        UserAiConfig row = new UserAiConfig(); row.setBaseUrl(url); row.setChatModel("qwen");
        when(mapper.selectOne(any())).thenReturn(row);
    }
}
