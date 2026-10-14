-- =============================================================================
-- reset-doc-callback.sql —— modules/internal 的回调测试，每个方法前把用到的行恢复成初始态
--
-- 【为什么需要它】
-- 回调测试是**改状态**的：一条 PENDING 的文档推成 READY 之后，
-- 下一个用例再想验"PENDING → PARSING"就没地方站了。而 H2 内存库在整个测试 JVM
-- 里是共享的（同一个 profile → 同一个 Spring 上下文 → 同一个 kbdemo 库），
-- 用例之间的顺序又不保证，所以每个方法前必须自己把现场摆回来。
--
-- 【为什么是 DELETE + INSERT，不是 DROP + CREATE】
-- 同 reset-kb-grant.sql：DROP 会让 Hikari 连接池里缓存的 PreparedStatement
-- 指向已删掉的表，在 H2 上可能直接抛错。表结构不动，麻烦小得多。
--
-- 【为什么用 kb_id = 9099 这个**不存在**的知识库，以及为什么是 981x 这段 id】
-- 这些文档是纯粹的回调靶子，不该被别的测试看见：
--   - 挂在 9002 上会让 KbCrudWebTest 的 docCount / readyCount 断言假红；
--   - 真的往 kb_info 里插一个 9099，又会改变 /api/kb 列表的可见性断言。
-- H2 里没有外键约束（V1 里也没有），所以悬空的 kb_id 是合法的。
--
-- id 段也是**刻意挑的**：KbCrudWebTest 的级联删除用例用了 doc 9801 / segment 9901，
-- 第一版这里也用了 9801，结果那条用例在 INSERT 时撞主键（实测）。
-- 9xxx 段现在被这样瓜分：9001~9004 种子库、910x/920x 用例自造库、950x 授权、
-- 9601~9602 种子文档、9701~9703 种子切片、9801/9901 级联用例。
-- 本类独占 9810~9819，DELETE 也严格限定在这段里，不动别人一行。
--
-- 【四个靶子覆盖四类判据】
--   9811 PENDING  v1  —— 正常前进（PENDING→PARSING→EMBEDDING→READY）
--   9812 PENDING  v2  —— 版本判据（回调带 v1 = STALE，带 v3 = UNKNOWN）
--   9813 EMBEDDING v1 —— 带残留 error_message，用来验"成功推进时它会被清掉"
--   9814 READY    v1  —— 终态，用来验"迟到的 PARSING 不会把它打回去"
-- =============================================================================

DELETE FROM kb_doc WHERE id >= 9810 AND id < 9820;
DELETE FROM ai_retrieval_log;

INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, file_size,
                    status, chunk_count, index_version, error_message, uploaded_by)
VALUES (9811, 9099, '回调靶子-正常前进', 'a.pdf',  'pdf',  1024, 'PENDING',   0, 1, NULL,               2),
       (9812, 9099, '回调靶子-版本 v2',  'b.docx', 'docx', 2048, 'PENDING',   0, 2, NULL,               2),
       (9813, 9099, '回调靶子-残留报错', 'c.md',   'md',    512, 'EMBEDDING', 7, 1, '上次失败：解析超时', 2),
       (9814, 9099, '回调靶子-已就绪',   'd.txt',  'txt',   256, 'READY',    11, 1, NULL,               2);
