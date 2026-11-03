package com.itwangkai.kb.modules.aiconfig.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import lombok.ToString;
import java.time.LocalDateTime;

/** 平台唯一聊天配置；updatedBy 仅审计，不参与密钥归属。 */
@Data
@TableName("platform_ai_config")
public class PlatformAiConfig {
    @TableId(type = IdType.INPUT)
    private Long id;
    private String provider;
    private String baseUrl;
    private String chatModel;
    @ToString.Exclude
    private String apiKeyCipher;
    private String apiKeyHint;
    private Long updatedBy;
    private LocalDateTime createdAt;
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime updatedAt;
}
