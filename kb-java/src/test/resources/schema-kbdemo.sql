-- =============================================================================
-- schema-kbdemo.sql —— 知识库模块（modules/kb）的 H2 测试表
--
-- 【这不是 V1__init_schema.sql 的副本，也别把它改成副本】
-- 它只建 modules/kb 的查询真正碰到的表与列，为的是：
--   1) 能在 `mvn test` 里跑通 mapper 的 XML（KbInfoMapper.xml / KbPermissionMapper.xml），
--      包括 `id IN (...)` 这种拼串、count 与 select 条件是否一致、级联删除的顺序；
--   2) 不依赖本机 MySQL 是否在跑。
--
-- 【与真实 MySQL 的两处已知差异，不要被测试的绿色骗到】
--   - **没有索引**。H2 的建表语法不接受 MySQL 的 `KEY name (col)`，
--     而且这里只有几十行，索引存不存在不影响结果 —— 索引是否真的被用上，
--     只能拿 `EXPLAIN` 在真库上看（那属于真机验证脚本的活）。
--   - **`ON UPDATE CURRENT_TIMESTAMP` 不保证生效**（H2 对它的支持与 MySQL 不完全一致）。
--     所以"编辑之后 updated_at 有没有往前走"这条**不在本测试里断言**，
--     它由 tools/verify/kb_crud.py 在真实 MySQL 上验。
--
-- 【与 V1 的一处刻意不同】
--   主键不带 AUTO_INCREMENT。V1 里就是不带（主键由雪花算法生成），
--   这里保持一致，KbInfo 上的 @TableId(ASSIGN_ID) 负责生成。
--   （test 的 mpdemo profile 把全局 id-type 设成了 auto，靠实体注解覆盖回来 ——
--    这也顺带验证了"实体注解优先于全局配置"这件事确实成立。）
-- =============================================================================

DROP TABLE IF EXISTS kb_doc_segment;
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
    title       VARCHAR(255) NOT NULL,
    file_name   VARCHAR(255) NOT NULL,
    file_type   VARCHAR(16)  NOT NULL,
    file_size   BIGINT       NOT NULL DEFAULT 0,
    status      VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    chunk_count INT          NOT NULL DEFAULT 0,
    uploaded_by BIGINT       NOT NULL,
    created_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted     TINYINT      NOT NULL DEFAULT 0
);

CREATE TABLE kb_doc_segment (
    id            BIGINT      NOT NULL PRIMARY KEY,
    doc_id        BIGINT      NOT NULL,
    kb_id         BIGINT      NOT NULL,
    chunk_index   INT         NOT NULL,
    heading_path  VARCHAR(512),
    page_no       INT,
    dept_id       BIGINT,
    content_hash  VARCHAR(64),
    index_version INT         NOT NULL DEFAULT 1,
    created_at    TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted       TINYINT     NOT NULL DEFAULT 0
);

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
INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, file_size, status, chunk_count, uploaded_by) VALUES
    (9601, 9002, '研发规范 v1', 'rd-spec.pdf', 'pdf', 10240, 'READY',   10, 2),
    (9602, 9002, '待解析的草稿', 'draft.docx', 'docx', 2048, 'PENDING',  0, 2);

INSERT INTO kb_doc_segment (id, doc_id, kb_id, chunk_index, heading_path, index_version) VALUES
    (9701, 9601, 9002, 0, '研发规范 > 一、分支策略', 1),
    (9702, 9601, 9002, 1, '研发规范 > 二、发布流程', 1),
    (9703, 9601, 9002, 2, '研发规范 > 三、回滚',     1);
