-- =============================================================================
-- schema-kbdemo.sql —— 知识库域（modules/kb + modules/doc + modules/internal）的 H2 测试表
--
-- 【这不是 V1__init_schema.sql 的副本，也别把它改成副本】
-- 它只建这些模块的查询真正碰到的表与列，为的是：
--   1) 能在 `mvn test` 里跑通 mapper 的 XML（KbInfoMapper.xml / KbPermissionMapper.xml /
--      KbDocMapper.xml），包括 `id IN (...)` 这种拼串、count 与 select 条件是否一致、
--      条件更新（WHERE 里的乐观锁）到底命中了几行；
--   2) 不依赖本机 MySQL 是否在跑。
--
-- 【2026-10-14 扩过一次】原来只有 kb 模块的表。Step 2 的 modules/doc 与 modules/internal
-- 落地后补了两处，都不是"顺手多加几列"：
--   - kb_doc 补齐了实体映射的**全部**列（原来只有查询用到的那些）。
--     少了任何一列，MyBatis-Plus 的 selectById（它 SELECT 所有映射列）会直接报列不存在。
--   - 新增 ai_retrieval_log。
--
-- 【2026-10-15 再扩一次】modules/chat 落地（§3.6.1~3.6.4 会话四件套 + §3.6.6 检索调试）
-- 后新增 chat_session / chat_message。同样按"实体映射的全部列"建 —— 这两张表里
-- chat_message 没有 updated_at（V1 就没有），chat_session 有，别顺手给两者写成一样。
-- citations 在真实表里是 JSON，这里退化成 VARCHAR，理由与 extra_meta / segment_ids 相同。
--
-- 【2026-10-16 再扩一次】modules/aiconfig 落地（每用户在界面上填自己的 API Key +
-- 选模型）后新增 user_ai_config。它对应 V5 迁移，**是这张脚本里唯一没有 deleted 列的
-- 业务表**，别照着其它表"顺手补齐"。
--
-- 【与真实 MySQL 的三处已知差异，不要被测试的绿色骗到】
--   - **没有索引**。H2 的建表语法不接受 MySQL 的 `KEY name (col)`，
--     而且这里只有几十行，索引存不存在不影响结果 —— 索引是否真的被用上，
--     只能拿 `EXPLAIN` 在真库上看（那属于真机验证脚本的活）。
--   - **`ON UPDATE CURRENT_TIMESTAMP` 不保证生效**（H2 对它的支持与 MySQL 不完全一致）。
--     "改了之后 updated_at 有没有往前走"这几条**都不在本套测试里断言**，
--     由 tools/verify/ 下的脚本在真实 MySQL 上验（kb_crud.py、password_flow.py、
--     internal_gate.py 各管一段）。
--   - **JSON 列一律退化成 VARCHAR**（extra_meta / segment_ids）。原因是 H2 的 JSON
--     类型会把值规范化后再读出来，"存进去的就是这串字符"这条断言会变松。
--     MySQL 的 JSON 列真的收得下序列化结果，同样只能在真库上验。
--
-- 【与 V1 的一处刻意不同】
--   主键不带 AUTO_INCREMENT。V1 里就是不带（主键由雪花算法生成），
--   这里保持一致，实体上的 @TableId(ASSIGN_ID) 负责生成。
--   （test 的 mpdemo/kbdemo profile 把全局 id-type 设成了 auto，靠实体注解覆盖回来 ——
--    这也顺带验证了"实体注解优先于全局配置"这件事确实成立。）
-- =============================================================================

DROP TABLE IF EXISTS platform_ai_config;
DROP TABLE IF EXISTS user_ai_config;
DROP TABLE IF EXISTS chat_message;
DROP TABLE IF EXISTS chat_session;
DROP TABLE IF EXISTS ai_retrieval_log;
DROP TABLE IF EXISTS kb_doc;
DROP TABLE IF EXISTS kb_grant;
DROP TABLE IF EXISTS kb_info;
DROP TABLE IF EXISTS sys_user;
DROP TABLE IF EXISTS sys_dept;

CREATE TABLE sys_dept (
    id         BIGINT      NOT NULL PRIMARY KEY,
    parent_id  BIGINT      NOT NULL DEFAULT 0,
    name       VARCHAR(64) NOT NULL,
    sort       INT         NOT NULL DEFAULT 10,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted    TINYINT     NOT NULL DEFAULT 0
);

CREATE TABLE sys_user (
    id         BIGINT       NOT NULL PRIMARY KEY,
    username   VARCHAR(32)  NOT NULL,
    password   VARCHAR(100) NOT NULL,
    nickname   VARCHAR(64),
    dept_id    BIGINT,
    roles      VARCHAR(128),
    status     TINYINT      NOT NULL DEFAULT 1,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted    TINYINT      NOT NULL DEFAULT 0
);

CREATE TABLE kb_info (
    id              BIGINT       NOT NULL PRIMARY KEY,
    name            VARCHAR(64)  NOT NULL,
    code            VARCHAR(32)  NOT NULL,
    description     VARCHAR(512),
    visibility      VARCHAR(16)  NOT NULL DEFAULT 'PRIVATE',
    chunk_size      INT          NOT NULL DEFAULT 500,
    chunk_overlap   INT          NOT NULL DEFAULT 75,
    embedding_model VARCHAR(64),
    owner_id        BIGINT       NOT NULL,
    created_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted         TINYINT      NOT NULL DEFAULT 0
);

CREATE TABLE kb_grant (
    id               BIGINT      NOT NULL PRIMARY KEY,
    kb_id            BIGINT      NOT NULL,
    subject_type     VARCHAR(8)  NOT NULL,
    subject_id       BIGINT      NOT NULL,
    perm_level       VARCHAR(8)  NOT NULL,
    include_sub_dept TINYINT     NOT NULL DEFAULT 1,
    granted_by       BIGINT      NOT NULL,
    granted_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted          TINYINT     NOT NULL DEFAULT 0
);

CREATE TABLE kb_doc (
    id          BIGINT       NOT NULL PRIMARY KEY,
    kb_id       BIGINT       NOT NULL,
    -- V6 新增：文档归属部门。重建索引用它保持原可见范围（不能拿操作者的部门顶替）。
    -- 允许 NULL，因为 V6 之前上传的历史行没有值 —— 那些文档不能重建索引。
    dept_id     BIGINT,
    title       VARCHAR(255) NOT NULL,
    file_name   VARCHAR(255) NOT NULL,
    file_type   VARCHAR(16)  NOT NULL,
    file_size   BIGINT       NOT NULL DEFAULT 0,
    file_md5    VARCHAR(32),
    oss_key     VARCHAR(512),
    status      VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    chunk_count INT          NOT NULL DEFAULT 0,
    index_version INT        NOT NULL DEFAULT 1,
    error_message VARCHAR(512),
    page_count  INT,
    ocr         TINYINT      NOT NULL DEFAULT 0,
    heading_path_count INT   NOT NULL DEFAULT 0,
    tags        VARCHAR(255),
    -- 真实列是 JSON（V1）。这里故意用 VARCHAR：
    --   1) H2 的 JSON 类型会把值规范化后再读出来，断言"存进去的就是这串字符"会变得不精确；
    --   2) 本表目前没有任何写入方（extra_meta 来自 §3.5.1 的上传表单，属 Step 3）。
    -- MySQL 真的能收下 JSON 这件事由 tools/verify/internal_gate.py 在真库上验。
    extra_meta  VARCHAR(2000),
    uploaded_by BIGINT       NOT NULL,
    created_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted     TINYINT      NOT NULL DEFAULT 0
);

-- ---------------------------------------------------------------------------
-- ai_retrieval_log —— #37 检索日志上报的落点（Step 2 新增）
--
-- 与 V1 的两处刻意不同：
--   * segment_ids 用 VARCHAR 而不是 JSON。理由同上面的 extra_meta ——
--     H2 的 JSON 列会把值规范化，断言就变松了。这里要断的是**服务层序列化出来的那串字符**；
--     "MySQL 的 JSON 列真的收得下它"由 tools/verify/internal_gate.py 在真库上验。
--   * 没有索引。本表在测试里最多几十行，索引存不存在不影响结果（同文件头那条说明）。
-- ---------------------------------------------------------------------------
CREATE TABLE ai_retrieval_log (
    id          BIGINT        NOT NULL PRIMARY KEY,
    trace_id    VARCHAR(64)   NOT NULL,
    -- 真实库这列由 V4 迁移加上（kb_id BIGINT NULL + idx_kb_created）。
    -- H2 这边模拟不了索引（见文件头的"没有索引"那段），只补列。
    -- 注意**允许 NULL**：V4 之前的历史行没有归属，测试里也刻意留了 kb_id 为 NULL 的行，
    -- 用来钉住"NULL 不计入任何按库统计"这条行为。
    kb_id       BIGINT,
    session_id  BIGINT,
    message_id  BIGINT,
    question    VARCHAR(2000) NOT NULL,
    hit         TINYINT       NOT NULL DEFAULT 0,
    rejected    TINYINT       NOT NULL DEFAULT 0,
    top_score   DECIMAL(6,5),
    segment_ids VARCHAR(4000),
    latency_ms  INT           NOT NULL DEFAULT 0,
    created_at  TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);


-- kb_doc_segment 原来建在这里（V1 的第 6 张表）。2026-10-19 删掉了：
-- 它从建成那天起就没有任何写入方，切片元数据与正文都在 kb-ai 的 chunk 表里，
-- 引用溯源改成 Java 直连 kb-ai 的 /ai/segment 取。真库由 V7 删表，H2 这份直接不建
-- （H2 的 schema 是手写的，不走 Flyway —— 两边必须同时改，否则"测试全绿、真库缺表"）。


-- ---------------------------------------------------------------------------
-- chat_session / chat_message —— §3.6.1~3.6.4 会话四件套的落点（2026-10-15 新增）
--
-- 与 V1 的三处刻意不同：
--   * kb_ids / citations 用 VARCHAR 而不是 JSON。理由同 extra_meta /
--     segment_ids —— H2 的 JSON 列会把值规范化后读出来，"服务层序列化出来的
--     就是这串字符"这条断言会变松。MySQL 那边真的收得下 JSON 由
--     tools/verify/chat_api.py 在真库上验。
--   * 没有索引（同本文件头那条说明）。
--   * 注意 chat_message **没有 updated_at 列**，V1 里就没有 —— 别顺手补上，
--     补了反而会让"软删消息有没有顺带写 updated_at"变成一个假问题。
-- ---------------------------------------------------------------------------
CREATE TABLE chat_session (
    id              BIGINT       NOT NULL PRIMARY KEY,
    user_id         BIGINT       NOT NULL,
    title           VARCHAR(128) NOT NULL DEFAULT '新会话',
    kb_ids          VARCHAR(2000),
    last_message_at TIMESTAMP(3),
    created_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    -- V1 里这一列带 ON UPDATE CURRENT_TIMESTAMP(3)。H2 对它的支持与 MySQL 不一致，
    -- 这里**故意不加** —— 加了会给人"H2 也验过"的错觉，而实际验不了。
    updated_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted         TINYINT      NOT NULL DEFAULT 0
);

CREATE TABLE chat_message (
    id         BIGINT       NOT NULL PRIMARY KEY,
    session_id BIGINT       NOT NULL,
    role       VARCHAR(16)  NOT NULL,
    content    VARCHAR(8000) NOT NULL,
    citations  VARCHAR(4000),
    latency_ms INT,
    rejected   TINYINT      NOT NULL DEFAULT 0,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted    TINYINT      NOT NULL DEFAULT 0
);

-- ---------------------------------------------------------------------------
-- user_ai_config —— 每用户的 AI 凭据与模型选择（2026-10-16 新增，对应 V5 迁移）
--
-- 与 V5 的三处刻意不同（都是"H2 验不了/不该假装验"的那一类）：
--   * **没有 idx_user 索引**（H2 不接受 MySQL 的 `KEY name (col)`，同文件头那条说明）。
--   * **updated_at 不带 ON UPDATE**。理由同 chat_session —— H2 对它的支持与 MySQL
--     不一致，加了会给人"H2 也验过"的错觉。"保存配置后 updated_at 有没有往前走"
--     由 tools/verify/user_ai_config.py 在真库上验。
--   * **这一张表没有 deleted 列**（V5 里就没有，不是漏了）。所以它也不会被
--     mybatis-plus 的 logic-delete 接管 —— 本表的实体里根本没有 deleted 字段，
--     手写 SQL 里也不该冒出一个 `deleted = 0`。
--
-- api_key_cipher 在 H2 里就是普通 VARCHAR：这里要断的是"存进去的那串 base64
-- 不是明文、且两次加密同一把 Key 得到的结果不同"，这两条 H2 完全能验
-- （加解密本身是纯 Java 的，不依赖数据库类型）。
-- ---------------------------------------------------------------------------
CREATE TABLE user_ai_config (
    id             BIGINT       NOT NULL PRIMARY KEY,
    user_id        BIGINT       NOT NULL,
    provider       VARCHAR(32)  NOT NULL DEFAULT 'custom',
    base_url       VARCHAR(255) NOT NULL,
    chat_model     VARCHAR(128),
    api_key_cipher VARCHAR(1024),
    api_key_hint   VARCHAR(32),
    created_at     TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at     TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);

-- V8 平台单例；H2 不验证 MySQL ON UPDATE 时间戳。
CREATE TABLE platform_ai_config (
    id BIGINT NOT NULL PRIMARY KEY CHECK (id = 1),
    provider VARCHAR(32), base_url VARCHAR(255), chat_model VARCHAR(128),
    api_key_cipher VARCHAR(1024), api_key_hint VARCHAR(32), updated_by BIGINT,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);
INSERT INTO platform_ai_config (id) VALUES (1);

-- ===== 种子：部门树 =====
-- 1000 总公司 ├─ 1001 研发部 ├─ 1003 前端组
--             └─ 1002 人力资源部
-- 这样 1003（前端组）有一个**严格祖先 1001**，可以用来验"祖先部门授权 + include_sub_dept"
-- 这条最容易理解错的规则。
INSERT INTO sys_dept (id, parent_id, name, sort) VALUES
    (1000, 0,    '总公司',     10),
    (1001, 1000, '研发部',     10),
    (1002, 1000, '人力资源部', 20),
    (1003, 1001, '前端组',     10);

-- ===== 种子：用户 =====
-- password 全部是 admin123456 的真实 BCrypt 哈希（与 V3 迁移里那个一致），
-- 这样测试可以走真实的登录流程拿 token，而不是绕过安全层造一个假的 Authentication。
INSERT INTO sys_user (id, username, password, nickname, dept_id, roles, status) VALUES
    (1, 'admin',    '$2b$10$EOl7.9pw4je6pFURDHYnO.UazWseUVzNQFx5LeP2L6frF8zLfHhsa', '系统管理员', 1000, 'USER,KB_ADMIN', 1),
    (2, 'zhangsan', '$2b$10$EOl7.9pw4je6pFURDHYnO.UazWseUVzNQFx5LeP2L6frF8zLfHhsa', '张三',       1001, 'USER',          1),
    (3, 'lisi',     '$2b$10$EOl7.9pw4je6pFURDHYnO.UazWseUVzNQFx5LeP2L6frF8zLfHhsa', '李四',       1002, 'USER',          1),
    (4, 'wangwu',   '$2b$10$EOl7.9pw4je6pFURDHYnO.UazWseUVzNQFx5LeP2L6frF8zLfHhsa', '王五',       1003, 'USER',          1);

-- ===== 种子：知识库 =====
-- 四个库覆盖四种可见性来源，缺一个就测不全权限判定：
--   9001 INTERNAL  → 全公司可读（谁都不该能 MANAGE 它，除了 owner）
--   9002 PRIVATE   → 只有 owner(zhangsan) 和显式授权能看到；带文档，用来测 20002
--   9003 PRIVATE   → owner 是 lisi，无任何授权 → 除了 lisi 谁都看不到
--   9004 PRIVATE   → owner 是 lisi，但授给 DEPT 1000 且含子部门 → 全公司可读、不可管
INSERT INTO kb_info (id, name, code, description, visibility, chunk_size, chunk_overlap, owner_id) VALUES
    (9001, '员工制度库', 'staff_policy', '考勤、假期、报销等制度', 'INTERNAL', 500, 75, 3),
    (9002, '研发内部库', 'rd_internal',  '研发流程与规范',        'PRIVATE',  500, 75, 2),
    (9003, '人事私有库', 'hr_private',   '只有李四能看',          'PRIVATE',  500, 75, 3),
    (9004, '部门共享库', 'dept_shared',  '授给总公司及其子部门',   'PRIVATE',  800, 120, 3);

INSERT INTO kb_grant (id, kb_id, subject_type, subject_id, perm_level, include_sub_dept, granted_by) VALUES
    (9501, 9004, 'DEPT', 1000, 'READ', 1, 3);

-- ===== 种子：文档（挂在 9002 上，用来验统计与"库内仍有文档"）=====
INSERT INTO kb_doc (id, kb_id, dept_id, title, file_name, file_type, file_size, status, chunk_count, uploaded_by) VALUES
    (9601, 9002, 1001, '研发规范 v1', 'rd-spec.pdf', 'pdf', 10240, 'READY',   10, 2),
    (9602, 9002, 1001, '待解析的草稿', 'draft.docx', 'docx', 2048, 'PENDING',  0, 2);

-- （原来这里有三行 kb_doc_segment 种子，2026-10-19 随表一起删掉了。
--   9601 的 chunk_count = 10 是 kb_doc 上的计数器，不依赖切片表，断言不用改。）
