package com.itwangkai.kb.modules.aiconfig.service;

import com.itwangkai.kb.ai.AiCredential;
import com.itwangkai.kb.modules.aiconfig.dto.*;

public interface PlatformAiConfigService {
    AiConfigVO get();
    void save(AiConfigSaveReq req);
    void clearApiKey();
    AiConfigTestVO test(AiConfigTestReq req);
    AiCredential credential();
}
