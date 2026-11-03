package com.itwangkai.kb.modules.aiconfig.dto;

/** 管理员读取的平台配置：不返回明文、密文或部署密钥。 */
public record AiConfigVO(
        String provider, String baseUrl, String chatModel, boolean hasApiKey,
        String apiKeyHint, String updatedAt, boolean configured, String source) {
    /** 仅供已退役服务兼容历史数据，聊天不再读取个人配置。 */
    public AiConfigVO(String provider, String baseUrl, String chatModel, boolean hasApiKey,
                      String apiKeyHint, String updatedAt) {
        this(provider, baseUrl, chatModel, hasApiKey, apiKeyHint, updatedAt, true, "legacy");
    }
    /** 没有平台覆盖时沿用部署配置，不代表部署模型一定可用。 */
    public static AiConfigVO empty() {
        return new AiConfigVO(null, null, null, false, null, null, false, "deployment");
    }
}
