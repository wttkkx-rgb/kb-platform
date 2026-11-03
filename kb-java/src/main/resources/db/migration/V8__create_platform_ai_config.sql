-- 平台共享聊天配置：不迁移、不删除旧 user_ai_config；密文 AAD 使用平台固定域（-1），与更新者无关。
-- 预建空单例让首次保存也能 SELECT ... FOR UPDATE，防止多管理员并发丢失密钥更新。
CREATE TABLE platform_ai_config (
    id BIGINT NOT NULL,
    provider VARCHAR(32) NULL,
    base_url VARCHAR(255) NULL,
    chat_model VARCHAR(128) NULL,
    api_key_cipher VARCHAR(1024) NULL COMMENT 'AES-GCM密文，固定平台AAD，不绑定updated_by',
    api_key_hint VARCHAR(32) NULL,
    updated_by BIGINT NULL COMMENT '最后更新管理员，仅审计',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    CONSTRAINT chk_platform_ai_config_singleton CHECK (id = 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='平台唯一聊天模型配置';

INSERT INTO platform_ai_config (id) VALUES (1);
