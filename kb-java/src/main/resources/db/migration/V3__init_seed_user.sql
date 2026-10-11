-- =============================================================================
-- V3__init_seed_user.sql
-- 初始用户种子。让 /api/auth/login、/api/auth/me、/api/depts/tree 开箱就能跑通。
--
-- 密码哈希是用 BCrypt 真实生成的（cost=10，60 字符，$2b$ 前缀），不是手写占位串。
-- 三个账号的明文都是：admin123456
--
--   ！！！ 这只是开发用初始密码，上线前必须改 ！！！
--   改法：登录后用 PUT /api/users/{id} 不会改密码（该接口没有 password 字段，
--   属文档设计），目前直接改库最省事：
--       UPDATE sys_user SET password = '<新哈希>' WHERE username='admin';
--
--   生成新哈希（当时就是这么生成这三个的，cost=10，$2b$ 前缀）：
--       python -c "import bcrypt;print(bcrypt.hashpw(b'新密码', bcrypt.gensalt(10)).decode())"
--   生成完**务必实测一次**：拿新密码调 POST /api/auth/login，能拿到 token 才算数。
--   别只看字符串长得像不像 —— 前缀写成 $2a$/$2y$、或 cost 与后端不一致，都可能匹配失败。
--
-- 【为什么现在才播用户】
-- V2 的时候故意没播 —— 那时 pom 里还没有 Spring Security，手上没有可信的
-- PasswordEncoder，凑出来的哈希根本没法验证对错。
-- 现在 security 已引入，这个 $2b$ 串是**实测过**的：用 admin123456 调
-- POST /api/auth/login 能正常拿到 token（2026-10-11 在真实 MySQL 上验证）。
-- 有证据再当种子数据，避免出现"用户插进去了但永远登不上"这种查半天的问题
-- （salt 与 hash 不配套就正是这个症状）。
--
-- 【为什么 ID 用 1/2/3 而不是雪花号】
-- 这三个是人工指定的固定账号，小号在演示和排错时更好认（对应部门也用了
-- 1000/1001/1002 这种小号）。通过接口新建的用户仍然是雪花 ID，两者混用无害，
-- 都是 BIGINT。别为了"整齐"把这里的 ID 也改成雪花号 —— 那样演示时要对着
-- 19 位数字找账号。
--
-- 【roles 为什么是逗号串】
-- 表结构里 roles 是 VARCHAR(128)，存 'USER,KB_ADMIN' 这种形式，
-- 拆分/拼接统一在 UserConverter 里做，不散落在各处。
-- =============================================================================

INSERT INTO sys_user (id, username, password, nickname, dept_id, roles, status) VALUES
    (1, 'admin',    '$2b$10$EOl7.9pw4je6pFURDHYnO.UazWseUVzNQFx5LeP2L6frF8zLfHhsa', '系统管理员', 1000, 'USER,KB_ADMIN', 1),
    (2, 'zhangsan', '$2b$10$EOl7.9pw4je6pFURDHYnO.UazWseUVzNQFx5LeP2L6frF8zLfHhsa', '张三',       1001, 'USER',          1),
    (3, 'lisi',     '$2b$10$EOl7.9pw4je6pFURDHYnO.UazWseUVzNQFx5LeP2L6frF8zLfHhsa', '李四',       1002, 'USER',          1);
