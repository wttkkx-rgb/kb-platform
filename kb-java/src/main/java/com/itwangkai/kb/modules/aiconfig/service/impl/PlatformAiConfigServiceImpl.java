package com.itwangkai.kb.modules.aiconfig.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.itwangkai.kb.ai.AiCredential;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.TimeFormat;
import com.itwangkai.kb.modules.aiconfig.crypto.ApiKeyCipher;
import com.itwangkai.kb.modules.aiconfig.dto.*;
import com.itwangkai.kb.modules.aiconfig.entity.PlatformAiConfig;
import com.itwangkai.kb.modules.aiconfig.mapper.PlatformAiConfigMapper;
import com.itwangkai.kb.modules.aiconfig.policy.AiEndpointPolicy;
import com.itwangkai.kb.modules.aiconfig.probe.AiEndpointProbe;
import com.itwangkai.kb.modules.aiconfig.service.PlatformAiConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Slf4j
@Service
@RequiredArgsConstructor
public class PlatformAiConfigServiceImpl implements PlatformAiConfigService {
    private static final long SINGLETON_ID = 1L;
    // 用户 ID 为正数；独立负值使平台密文不能按任一管理员/员工身份解密。
    private static final long PLATFORM_CIPHER_OWNER = -1L;
    private final PlatformAiConfigMapper mapper;
    private final ApiKeyCipher cipher;
    private final AiEndpointProbe probe;
    private final AiEndpointPolicy endpointPolicy;

    @Override public AiConfigVO get() {
        PlatformAiConfig row = mapper.selectById(SINGLETON_ID);
        if (!configured(row)) return AiConfigVO.empty();
        // 读接口不解密，也不向 Java/UI 取回部署级系统密钥。
        return new AiConfigVO(row.getProvider(), row.getBaseUrl(), row.getChatModel(),
                StringUtils.hasText(row.getApiKeyCipher()), row.getApiKeyHint(),
                TimeFormat.iso(row.getUpdatedAt()), true, "platform");
    }

    @Override @Transactional
    public void save(AiConfigSaveReq req) {
        String baseUrl = endpointPolicy.normalizeAndValidate(req.getBaseUrl());
        PlatformAiConfig row = lock();
        boolean sameEndpoint = baseUrl.equals(row.getBaseUrl());
        boolean newKey = StringUtils.hasText(req.getApiKey());
        if (newKey) {
            String plain = req.getApiKey().trim();
            row.setApiKeyCipher(cipher.encrypt(plain, PLATFORM_CIPHER_OWNER));
            row.setApiKeyHint(cipher.mask(plain));
        } else if (!sameEndpoint) {
            // 密钥与目标地址绑定，切地址时空 Key 表示该新地址免密，不能串用旧密钥。
            row.setApiKeyCipher(null);
            row.setApiKeyHint(null);
        }
        row.setProvider(req.getProvider().trim());
        row.setBaseUrl(baseUrl);
        row.setChatModel(req.getChatModel().trim());
        row.setUpdatedBy(UserContext.currentUserId());
        update(row);
        log.info("保存平台聊天模型 updatedBy={} provider={} 是否更新Key={}", row.getUpdatedBy(), row.getProvider(), newKey);
    }

    @Override @Transactional
    public void clearApiKey() {
        PlatformAiConfig row = lock();
        row.setApiKeyCipher(null);
        row.setApiKeyHint(null);
        row.setUpdatedBy(UserContext.currentUserId());
        update(row);
    }

    @Override public AiConfigTestVO test(AiConfigTestReq req) {
        PlatformAiConfig row = mapper.selectById(SINGLETON_ID);
        String candidate = StringUtils.hasText(req.getBaseUrl()) ? req.getBaseUrl()
                : row == null ? null : row.getBaseUrl();
        if (!StringUtils.hasText(candidate))
            throw new BizException(ResultCode.AI_NOT_CONFIGURED, "还没配置平台 API 地址，请管理员填写 baseUrl 再测试");
        String baseUrl = endpointPolicy.normalizeAndValidate(candidate);
        String key = "";
        if (StringUtils.hasText(req.getApiKey())) key = req.getApiKey().trim();
        else if (row != null && baseUrl.equals(row.getBaseUrl()) && StringUtils.hasText(row.getApiKeyCipher()))
            key = decrypt(row);
        var result = probe.listModels(baseUrl, key);
        return new AiConfigTestVO(result.models(), result.latencyMs(), baseUrl, result.message());
    }

    @Override public AiCredential credential() {
        PlatformAiConfig row = mapper.selectById(SINGLETON_ID);
        if (!configured(row)) return AiCredential.none();
        // 每次使用都校验：历史配置与白名单更新不能绕过 SSRF 防护。
        String baseUrl = endpointPolicy.normalizeAndValidate(row.getBaseUrl());
        return AiCredential.of(StringUtils.hasText(row.getApiKeyCipher()) ? decrypt(row) : "", baseUrl, row.getChatModel());
    }

    private static boolean configured(PlatformAiConfig row) {
        return row != null && StringUtils.hasText(row.getProvider())
                && StringUtils.hasText(row.getBaseUrl()) && StringUtils.hasText(row.getChatModel());
    }

    private PlatformAiConfig lock() {
        PlatformAiConfig row = mapper.lockSingleton();
        if (row == null) throw new IllegalStateException("平台模型配置单例缺失，请检查 V8 数据库迁移");
        return row;
    }

    private void update(PlatformAiConfig row) {
        // 显式 set null，绕过 MyBatis-Plus 默认 NOT_NULL 策略，确保清空密钥落库。
        mapper.update(null, Wrappers.<PlatformAiConfig>lambdaUpdate()
                .eq(PlatformAiConfig::getId, SINGLETON_ID)
                .set(PlatformAiConfig::getProvider, row.getProvider())
                .set(PlatformAiConfig::getBaseUrl, row.getBaseUrl())
                .set(PlatformAiConfig::getChatModel, row.getChatModel())
                .set(PlatformAiConfig::getApiKeyCipher, row.getApiKeyCipher())
                .set(PlatformAiConfig::getApiKeyHint, row.getApiKeyHint())
                .set(PlatformAiConfig::getUpdatedBy, row.getUpdatedBy()));
    }

    private String decrypt(PlatformAiConfig row) {
        try { return cipher.decrypt(row.getApiKeyCipher(), PLATFORM_CIPHER_OWNER); }
        catch (IllegalStateException | IllegalArgumentException e) {
            log.warn("平台 API Key 无法解密，需管理员重新配置");
            throw new BizException(ResultCode.AI_NOT_CONFIGURED, "平台 API Key 无法解密，请联系管理员重新填写");
        }
    }
}
