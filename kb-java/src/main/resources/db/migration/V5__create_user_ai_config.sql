-- =============================================================================
-- V5 —— 每用户的 AI 凭据与模型选择（user_ai_config）
--
-- 【为什么需要这张表】
--   用户的 API Key 要在界面上填、后端要读得到、而且**每个用户各存各的**
--   （2026-10-16 拍板）。既然按人存，就不能用本地文件（多用户并发写一个文件
--   要么丢更新要么得自己加锁，还得手工处理"谁是谁那一段"），所以落到库里。
--
-- 【Key 存的是密文，不是明文】
--   api_key_cipher 里是 AES-256-GCM 的 base64（iv || ciphertext || tag），
--   密钥来自 kb.ai.crypto-key（配置/环境变量，不进库）。加密与打码的实现见
--   modules/aiconfig/crypto/ApiKeyCipher。
--   ⚠️ 这层加密的边界要说清楚：它防的是「库被备份出去、DBA 顺手 SELECT、
--   异常堆栈/日志把凭据带出去」这几类**读侧**泄漏，
--   **不防**已经拿到主机读权限（能读到配置文件里那个密钥）的攻击者。
--   把它当"多一道防线"，不要当"万无一失"。
--
-- 【为什么这一张表没有 deleted 列】
--   项目里其它 9 张表都有 deleted（逻辑删除），这张刻意不加：
--     1) 它是「每个用户一行」的配置，没有"名字唯一"这回事 —— 而逻辑删除那一列
--        之所以到处都在，主要是为了绕开"加 UNIQUE 索引后『删了再建同名』会撞键"
--        （见 README 里那条约定）。这张表不需要绕。
--     2) 清空凭据的语义是 api_key_cipher 置 NULL（用户想换 Key，不是想留下历史）。
--        软删反而要处理"同一 user_id 已有一行 deleted=1 该 insert 还是 update"，
--        平白多一条分支。
--     3) 旧 Key 留着没有审计价值，只有泄漏风险。
--   → 唯一性由服务层保证（见 UserAiConfigServiceImpl：先按 user_id 查，
--     有就 updateById、没有就 insert）。**故意不建 UNIQUE 索引**，理由同上。
--
-- 【user_id 上为什么建普通索引而不是唯一索引】
--   见上一条。查询是 user_id = ? 等值查，普通索引足够，且留给"将来允许一个用户
--   配多套（比如按知识库分）"的余地 —— 真要那样只需再加一列区分，不用改索引类型。
--
-- 【api_key_cipher 为什么是 VARCHAR(1024)（这行算式别删）】
--   明文上限 512 字符（校验层的 @Size(max = 512)）+ 16 字节 GCM tag + 12 字节 IV
--   = 540 字节 → base64 之后 720 字符 → 取 1024 留余量。
--   原先这里写的是 512，是我算错了：那个宽度只够装 384 字节的密文，
--   长一点的 Key 会在**写入时**才撞列宽（MySQL 严格模式下直接报错），
--   而校验层看着是放行的。
--   ⚠️ 这段算式原来写在下面 api_key_cipher 的 COMMENT 里，而且是**跨行的两个字符串字面量**。
--   MySQL 在值上下文里会把相邻字面量拼起来（`SELECT 'a' 'b'` 得 `ab`），
--   但在 COMMENT 子句里**不拼**，直接 1064 语法错误 —— 而且报错信息把错处指在
--   第二行那个字符串上，看起来像"中文/括号有问题"，跟真正的原因（字面量不能跨行）
--   差了十万八千里。H2 也不走 Flyway，`mvn test` 全绿照样发现不了。
--   所以：**迁移脚本里的 COMMENT 一律写成一个字面量、一行内写完**，长说明放上面这种位置。
-- =============================================================================

CREATE TABLE user_ai_config (
    id             BIGINT       NOT NULL COMMENT '主键（雪花，IdType.ASSIGN_ID）',
    user_id        BIGINT       NOT NULL COMMENT '所属用户 → sys_user.id。每人一份',
    provider       VARCHAR(32)  NOT NULL DEFAULT 'custom'
        COMMENT '供应商标识（openai / dashscope / deepseek / moonshot / zhipu / custom）。仅用于回显与前端预设 baseUrl，后端不按它分支',
    base_url       VARCHAR(255) NOT NULL
        COMMENT 'OpenAI 兼容的 API 根地址（含版本段，如 https://api.deepseek.com/v1）。注意末尾不带斜杠，写入前由服务层规整',
    chat_model     VARCHAR(128) NULL
        COMMENT '对话/生成模型标识（如 deepseek-chat、qwen-max）。为空表示用供应商标识里那个默认模型',
    api_key_cipher VARCHAR(1024) NULL
        COMMENT 'API Key 密文：base64(12 字节随机 IV || GCM 密文 || 16 字节 tag)，AAD 绑 user_id。NULL = 尚未配置。宽度算式见文件头',
    api_key_hint   VARCHAR(32)  NULL
        COMMENT '打码后的回显提示（如 sk-****3f2a）。只有它允许出到响应里，明文永远不出库',
    created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_user (user_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '每用户的 AI 凭据与模型选择（key 为密文）';
