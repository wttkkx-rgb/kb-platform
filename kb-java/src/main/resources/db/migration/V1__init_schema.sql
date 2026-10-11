-- =============================================================================
-- V1__init_schema.sql
-- 企业智能知识库 Agent 平台 · Java 侧业务表初始化（9 张）
--
-- 权威来源：docs/项目二_Java后端接口与工程结构规划.md 第六节「数据表清单」
--           字段约束来自 3.1 / 3.2 / 3.3 / 3.4 / 3.5 / 3.6 / 3.7 各接口详情
--
-- 三条全局约定（文档 §1.6），全表统一遵守：
--   1) 主键 Long，雪花算法生成，**JSON 中序列化为 string**（防 JS 精度丢失）。
--      所以 DDL 里主键是 BIGINT 且没有 AUTO_INCREMENT —— ID 由应用侧
--      MyBatis-Plus(IdType.ASSIGN_ID) 生成，不由 MySQL 生成。
--   2) 逻辑删除：每张表都有 deleted(0/1)，配合 MyBatis-Plus 的 logic-delete-field。
--   3) 时间统一 DATETIME(3)（毫秒精度），DB 侧给默认值，不依赖应用赋值。
--
-- 两个刻意的设计决定，都是踩过坑才这么写的：
--
-- A) 唯一性不靠数据库唯一索引，靠服务层。
--    表里都有 deleted 逻辑删除列。如果给 name/code/(kb_id,subject_type,subject_id)
--    加 UNIQUE，那么「建同名 → 删掉 → 再建同名 → 再删掉」第二次删除时会撞唯一键
--    （两行 deleted=1 且业务键相同），而 MyBatis-Plus 的 delete 是 UPDATE deleted=1，
--    DB 无法像唯一索引那样排除软删行。所以这里只建普通索引满足查询，
--    唯一性由 Service 查一次（排除 deleted=1）来保证 —— 这也正是文档
--    §3.3.1 给出 20001「名称重复」、§3.4.1 给出 20003「已存在主体」的原因：
--    唯一性冲突是被设计成**业务错误**返回的，不是数据库异常。
--    若将来确实需要 DB 兜底，可加生成列：
--      alive_name VARCHAR(64) GENERATED ALWAYS AS (IF(deleted=0,name,NULL)) STORED,
--      UNIQUE KEY uk_name_alive (alive_name)
--    （NULL 在唯一索引里不冲突，软删行天然放行）—— 现在不做，保持结构简单。
--
-- B) kb_doc_segment 不含切片正文。
--    文档 §3.5.11 原话：「元数据存在 Java（MySQL），切片正文存在向量库」。
--    Java 侧只存定位信息，取正文时由 Java 调 Python /ai/segment。
--    与 §5.5 三条红线（不切片 / 不向量化 / 不持有 Embedding 模型）一致。
--    **不要**往这张表加 content 列。
-- =============================================================================


-- -----------------------------------------------------------------------------
-- 1. sys_user 系统用户
--    对应接口：/api/auth/login、/api/auth/me、/api/users*
-- -----------------------------------------------------------------------------
CREATE TABLE sys_user (
    id          BIGINT       NOT NULL                  COMMENT '主键（雪花 ID，JSON 序列化为 string）',
    username    VARCHAR(32)  NOT NULL                  COMMENT '登录名，2~32 字符，全局唯一（服务层保证）',
    password    VARCHAR(100) NOT NULL                  COMMENT 'BCrypt 哈希（$2a$ 60 字符；留 100 是为了将来换更强算法不用改表）',
    nickname    VARCHAR(32)  NOT NULL                  COMMENT '昵称，≤32（部门树 / 文档列表的 ownerName 来源）',
    dept_id     BIGINT       NOT NULL                  COMMENT '所属部门 → sys_dept.id（**权限过滤的唯一输入**，改它即实时改可检索范围）',
    roles       VARCHAR(128) NOT NULL DEFAULT 'USER'   COMMENT '角色码，逗号分隔，如 USER,KB_ADMIN（文档未单列角色表，内联存储；角色码不含逗号）',
    status      TINYINT      NOT NULL DEFAULT 1        COMMENT '1 启用 / 0 禁用（禁用=逻辑删除 + 踢下线）',
    created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    deleted     TINYINT      NOT NULL DEFAULT 0        COMMENT '逻辑删除：0 正常 / 1 已删除',
    PRIMARY KEY (id),
    KEY idx_username (username),
    KEY idx_dept (dept_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='系统用户';


-- -----------------------------------------------------------------------------
-- 2. sys_dept 部门
--    对应接口：/api/depts/tree、/api/depts
--    说明：树形结构用 parent_id 自关联（不用闭包表，数据量小、够用）。
--          接口返回的 userCount 是从 sys_user 现算的，不落列，避免计数漂移。
-- -----------------------------------------------------------------------------
CREATE TABLE sys_dept (
    id          BIGINT      NOT NULL                  COMMENT '主键（雪花 ID；种子数据用文档样例里的 1000/1001/1002 小号）',
    parent_id   BIGINT      NOT NULL DEFAULT 0        COMMENT '父部门 ID，根节点为 0',
    name        VARCHAR(32) NOT NULL                  COMMENT '部门名称，≤32',
    `sort`      INT         NOT NULL DEFAULT 0        COMMENT '同级排序，升序',
    created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    deleted     TINYINT     NOT NULL DEFAULT 0        COMMENT '逻辑删除：0 正常 / 1 已删除',
    PRIMARY KEY (id),
    KEY idx_parent (parent_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='部门';


-- -----------------------------------------------------------------------------
-- 3. kb_info 知识库
--    对应接口：/api/kb*（新建/列表/详情/编辑/删除）
--    说明：列表接口要的 docCount / readyCount / chunkCount 由 kb_doc 聚合现算，
--          不在这里冗余计数列 —— 文档 §3.4.3 明确「检索层无缓存脏读，实时取」，
--          同一思路，宁可多一次 GROUP BY 也不引入会漂移的计数。
-- -----------------------------------------------------------------------------
CREATE TABLE kb_info (
    id               BIGINT       NOT NULL                 COMMENT '主键（雪花 ID）',
    name             VARCHAR(64)  NOT NULL                 COMMENT '知识库名称，2~64 字符，唯一（服务层保证，冲突返回 20001）',
    code             VARCHAR(32)  NOT NULL                 COMMENT '英文标识，^[a-z0-9_-]{2,32}$，不传由服务端生成',
    description      VARCHAR(512)          NULL            COMMENT '描述，≤512，Agent 选库时判断用途',
    visibility       VARCHAR(16)  NOT NULL DEFAULT 'PRIVATE' COMMENT '可见性：PRIVATE 仅授权 / INTERNAL 全公司可读',
    chunk_size       INT          NOT NULL DEFAULT 500     COMMENT '切片长度，范围 200~2000（仅传给 Python，Java 不切片）',
    chunk_overlap    INT          NOT NULL DEFAULT 75      COMMENT '切片重叠长度，建议 chunkSize 的 10%~15%',
    embedding_model  VARCHAR(64)           NULL            COMMENT '向量模型标识；NULL = 沿用服务端配置',
    owner_id         BIGINT       NOT NULL                 COMMENT '创建人 → sys_user.id（列表接口 ownerName 由此 join）',
    created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '最后更新时间（列表接口 updatedAt）',
    deleted          TINYINT      NOT NULL DEFAULT 0       COMMENT '逻辑删除：0 正常 / 1 已删除',
    PRIMARY KEY (id),
    KEY idx_name (name),
    KEY idx_code (code),
    KEY idx_owner (owner_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='知识库';


-- -----------------------------------------------------------------------------
-- 4. kb_grant 知识库授权关系
--    对应接口：/api/kb/{id}/authorize（批量授权 / 查询 / 取消）
--    说明：企业场景的命门。关系只落在 Java（MySQL），检索时 Java 把 deptIds
--          传给 Python 做**向量层过滤**，不能先全量检索再在 Java 侧过滤。
-- -----------------------------------------------------------------------------
CREATE TABLE kb_grant (
    id                BIGINT      NOT NULL                COMMENT '主键（雪花 ID）',
    kb_id             BIGINT      NOT NULL                COMMENT '知识库 → kb_info.id',
    subject_type      VARCHAR(8)  NOT NULL                COMMENT '授权主体类型：DEPT / USER',
    subject_id        BIGINT      NOT NULL                COMMENT '部门 ID 或用户 ID（由 subject_type 决定指向）',
    perm_level        VARCHAR(8)  NOT NULL                COMMENT '权限级别：READ / WRITE / MANAGE',
    include_sub_dept  TINYINT     NOT NULL DEFAULT 1      COMMENT '部门授权是否含子部门：1 含 / 0 不含（仅 subject_type=DEPT 有意义）',
    granted_by        BIGINT      NOT NULL                COMMENT '授权人 → sys_user.id（列表接口 grantedByName 由此 join）',
    granted_at        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '授权时间（列表接口 grantedAt）',
    created_at        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    deleted           TINYINT     NOT NULL DEFAULT 0      COMMENT '逻辑删除：0 有效 / 1 已取消授权',
    PRIMARY KEY (id),
    KEY idx_kb_subject (kb_id, subject_type, subject_id)  COMMENT '文档 §6 指定：判某主体对某库是否已授权',
    KEY idx_subject (subject_type, subject_id)            COMMENT '/api/auth/me 反查：某用户/部门被授了哪些库'
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='知识库授权关系';


-- -----------------------------------------------------------------------------
-- 5. kb_doc 文档元数据
--    对应接口：/api/doc*（上传 / 列表 / 详情 / 状态 / 删除 / 重建索引 / 下载）
--    说明：文件实体在 OSS，这里只有元数据。oss_key 是 bucket 内的对象键，
--          对外只发预签名 URL（§3.5.10），不下发永久地址。
-- -----------------------------------------------------------------------------
CREATE TABLE kb_doc (
    id                  BIGINT       NOT NULL              COMMENT '主键（雪花 ID）',
    kb_id               BIGINT       NOT NULL              COMMENT '所属知识库 → kb_info.id',
    title               VARCHAR(255) NOT NULL              COMMENT '展示标题，默认取文件名',
    file_name           VARCHAR(255) NOT NULL              COMMENT '原始文件名（含后缀）',
    file_type           VARCHAR(16)  NOT NULL              COMMENT '文件类型：pdf / docx / md / txt（白名单见 §3.5.1）',
    file_size           BIGINT       NOT NULL DEFAULT 0    COMMENT '字节数（列表接口可按它排序）',
    file_md5            CHAR(32)              NULL         COMMENT '整文件 MD5，秒传判重依据（§3.5.2 先查 MD5，命中直接复用向量）',
    oss_key             VARCHAR(512)          NULL         COMMENT 'OSS 对象键（bucket 内部键，非公开 URL）',
    status              VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT '解析状态机：PENDING/PARSING/EMBEDDING/READY/FAILED（§1.7，流转只能走 DocStatusMachine）',
    chunk_count         INT          NOT NULL DEFAULT 0    COMMENT '切片数（EMBEDDING 阶段由回调累加）',
    index_version       INT          NOT NULL DEFAULT 1    COMMENT '索引版本号，重建索引时递增（新旧片段隔离/清理的依据）',
    error_message       VARCHAR(512)          NULL         COMMENT 'FAILED 时的失败原因',
    page_count          INT                   NULL         COMMENT '原文档页数，NULL = 非分页文档或未解析（§3.5.6）',
    ocr                 TINYINT      NOT NULL DEFAULT 0    COMMENT '是否走 OCR：1 是 / 0 否（§3.5.6）',
    heading_path_count  INT          NOT NULL DEFAULT 0    COMMENT '标题层级路径数（§3.5.6，用于判断切片结构质量）',
    tags                VARCHAR(255)          NULL         COMMENT '逗号分隔标签（§3.5.1 表单 tags）',
    extra_meta          JSON                  NULL         COMMENT '业务自定义元数据（§3.5.1 表单 extraMeta，JSON 字符串）',
    uploaded_by         BIGINT       NOT NULL              COMMENT '上传人 → sys_user.id（列表接口 uploadedByName 由此 join）',
    created_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '上传时间（列表默认排序字段）',
    updated_at          DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    deleted             TINYINT      NOT NULL DEFAULT 0    COMMENT '逻辑删除：0 正常 / 1 已删除',
    PRIMARY KEY (id),
    KEY idx_kb_status (kb_id, status)                      COMMENT '文档 §6 指定：列表按库+状态过滤，也是状态机查询的主路径',
    KEY idx_md5 (file_md5)                                 COMMENT '文档 §6 指定：秒传判重'
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='文档元数据';


-- -----------------------------------------------------------------------------
-- 6. kb_doc_segment 切片元数据（**不含正文**）
--    对应接口：/api/doc/{id}/segments/{segmentId}
--    红线：文档 §3.5.11「元数据存在 Java（MySQL），切片正文存在向量库」。
--          正文由 Java 调 Python /ai/segment 取回，此处绝不存 content。
--    注：{segmentId} 就是本表 id（Long 在 JSON 中序列化为 string，符合 §1.6）。
--        切片行由 Java 写入（§3.5.11 说元数据在 Java），写入时机见 Step 2/3：
--        §3.7.1 的 ingest 回调目前只带 chunkCount，不带切片清单，
--        届时需与 Python 侧约定回调里补 segments[] 或新增查询接口 —— 属 Step 3 契约问题。
-- -----------------------------------------------------------------------------
CREATE TABLE kb_doc_segment (
    id             BIGINT       NOT NULL                 COMMENT '主键（雪花 ID）；对外 {segmentId} 即此值的字符串形式',
    doc_id         BIGINT       NOT NULL                 COMMENT '所属文档 → kb_doc.id',
    kb_id          BIGINT       NOT NULL                 COMMENT '所属知识库 → kb_info.id（冗余，便于按库批量清理）',
    chunk_index    INT          NOT NULL                 COMMENT '切片在原文档中的序号，从 0 开始',
    heading_path   VARCHAR(512)          NULL            COMMENT '标题层级路径，如「员工手册 > 第三章 考勤 > 3.2 年假」（引用溯源展示）',
    page_no        INT                   NULL            COMMENT '原文页码，NULL = 非分页文档',
    dept_id        BIGINT                NULL            COMMENT '可见部门（**向量层过滤字段**，与 4.1 要求写入切片元数据的 dept_id 对应）',
    content_hash   VARCHAR(64)           NULL            COMMENT '切片正文哈希，用于去重与内容变更检测（正文本身在向量库）',
    index_version  INT          NOT NULL DEFAULT 1       COMMENT '索引版本，与 kb_doc.index_version 对应，用于新旧片段隔离',
    created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    deleted        TINYINT      NOT NULL DEFAULT 0       COMMENT '逻辑删除：0 正常 / 1 已删除',
    PRIMARY KEY (id),
    KEY idx_doc_version_chunk (doc_id, index_version, chunk_index) COMMENT '文档 §6 指定 (doc_id, index_version)；追加 chunk_index 是为了按序取回，且仍能服务前两列的查询',
    KEY idx_kb (kb_id)                                   COMMENT '删库/重建时按库批量清理切片'
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='切片元数据（正文在向量库，本表不存 content）';


-- -----------------------------------------------------------------------------
-- 7. chat_session 会话
--    对应接口：/api/chat/sessions*（创建 / 列表 / 删除）
--    说明：会话不写向量库（§3.6.4），删会话不影响检索。
--          列表接口的 messageCount 由 chat_message 现算。
-- -----------------------------------------------------------------------------
CREATE TABLE chat_session (
    id               BIGINT       NOT NULL               COMMENT '主键（雪花 ID）',
    user_id          BIGINT       NOT NULL               COMMENT '归属用户 → sys_user.id（列表只返回本人的会话）',
    title            VARCHAR(128) NOT NULL DEFAULT '新会话' COMMENT '标题，默认「新会话」，首轮问答后改写为问题摘要',
    kb_ids           JSON                  NULL          COMMENT '限定检索的知识库 ID 数组；NULL = 不限（实际仍与用户可见集合求交集）',
    last_message_at  DATETIME(3)           NULL          COMMENT '最后一条消息时间（列表排序字段）',
    created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    deleted          TINYINT      NOT NULL DEFAULT 0     COMMENT '逻辑删除：0 正常 / 1 已删除（连带其消息）',
    PRIMARY KEY (id),
    KEY idx_user_last (user_id, last_message_at)          COMMENT '会话列表：按用户取，按最近消息倒序'
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='问答会话';


-- -----------------------------------------------------------------------------
-- 8. chat_message 会话消息
--    对应接口：/api/chat/sessions/{id}/messages
--    说明：user 消息也入库（否则历史会话只有半边）。正文是 Markdown，可能很长，
--          用 MEDIUMTEXT（16MB）。citations 只在 assistant 消息上有。
-- -----------------------------------------------------------------------------
CREATE TABLE chat_message (
    id          BIGINT      NOT NULL                    COMMENT '主键（雪花 ID）；SSE start/done 事件里的 messageId 即此值',
    session_id  BIGINT      NOT NULL                    COMMENT '所属会话 → chat_session.id',
    `role`      VARCHAR(16) NOT NULL                    COMMENT '角色：user / assistant',
    content     MEDIUMTEXT  NOT NULL                    COMMENT '消息正文（Markdown；assistant 为模型输出，user 为提问）',
    citations   JSON                 NULL               COMMENT '引用列表数组，元素 {index,docId,docTitle,headingPath,pageNo,segmentId,snippet}（§3.6.5，仅 assistant）',
    latency_ms  INT                  NULL               COMMENT '该轮端到端耗时（仅 assistant；含 LLM）',
    rejected    TINYINT     NOT NULL DEFAULT 0          COMMENT '是否拒答：1 是 / 0 否（对应 40003，统计看板的拒答率来源）',
    created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    deleted     TINYINT     NOT NULL DEFAULT 0          COMMENT '逻辑删除：0 正常 / 1 已删除',
    PRIMARY KEY (id),
    KEY idx_session_created (session_id, created_at)    COMMENT '文档 §6 指定：按会话取历史消息，按时间正序'
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='会话消息';


-- -----------------------------------------------------------------------------
-- 9. ai_retrieval_log 检索日志
--    对应接口：/internal/ai/callback/retrieval-log（Python 回调上报）
--    说明：为「每周看一次 bad case」的迭代闭环提供数据源，落库后供
--          /api/kb/stats 与 topQueries 聚合（覆盖率 / 命中率 / 拒答率 / 延迟）。
-- -----------------------------------------------------------------------------
CREATE TABLE ai_retrieval_log (
    id           BIGINT        NOT NULL                 COMMENT '主键（雪花 ID）',
    trace_id     VARCHAR(64)   NOT NULL                 COMMENT '链路 ID（X-Trace-Id，全链路贯通浏览器→Java→Python）',
    session_id   BIGINT                 NULL            COMMENT '会话定位 → chat_session.id（可为空，检索调试不走会话）',
    message_id   BIGINT                 NULL            COMMENT '消息定位 → chat_message.id（可为空）',
    question     VARCHAR(2000) NOT NULL                 COMMENT '用户问题（**入库前做归一化**，供缓存 key 与频次聚合；上限对应 §3.6.5 的 2000 字符）',
    hit          TINYINT       NOT NULL DEFAULT 0       COMMENT '是否有召回：1 有 / 0 无（命中率分子）',
    rejected     TINYINT       NOT NULL DEFAULT 0       COMMENT '是否拒答：1 是 / 0 否（拒答率分子）',
    top_score    DECIMAL(6, 5)          NULL            COMMENT '召回最高分（0~1 的相似度；无召回时为 NULL）',
    segment_ids  JSON                   NULL            COMMENT '命中片段 ID 数组，用于 bad case 回溯',
    latency_ms   INT           NOT NULL DEFAULT 0       COMMENT '耗时（ms）',
    created_at   DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_created (created_at)                        COMMENT '文档 §6 指定：按时间范围做日趋势聚合',
    KEY idx_trace (trace_id)                            COMMENT '按链路 ID 反查一次问答的完整检索过程',
    KEY idx_question (question(64))                     COMMENT 'topQueries 按问题聚合（前缀索引，问题可长）'
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT ='AI 检索日志';
