-- =============================================================================
-- cleanup-kb-stats.sql —— KbStatsApiWebTest 每个方法**之后**的收尾
--
-- 【为什么必须收尾，而不是靠下一个方法前的重置】
--   本类与 KbCrudWebTest、DocApiWebTest 共用同一个 H2 内存库，而
--   **KbCrudWebTest 没有 @Sql 重置** —— 它断言 9002 的 `docCount == 2`、
--   `readyCount == 1`（种子里的 9601 READY + 9602 PENDING），靠的是"只动自己造的数据"。
--   本类往 9002 上加了 9931 / 9932 两篇，如果留着不收，KbCrudWebTest 跑到就会假红 ——
--   而失败信息（expected 2 but was 4）离真因（另一个测试类没打扫）隔得很远，
--   这种红是最费时间的一种。
--   两个测试类的执行先后由 JUnit 决定，不能靠"应该不会撞上"。
--
-- 【为什么整表删 ai_retrieval_log】
--   同 reset-kb-stats.sql 的说明：用例运行时用 JDBC 插的行拿的是显式小 id，
--   但整表删更简单、也更彻底（这张表的写入方只有 #37 回调，没有别的数据要留）。
--
-- 【执行时机】
--   Spring 的 @Sql 在 AFTER_TEST_METHOD 阶段执行，**在 @AfterEach 之后**。
--   所以 @AfterEach 里做的清理会被这里再兜一遍，不冲突。
-- =============================================================================

DELETE FROM ai_retrieval_log;
DELETE FROM kb_doc WHERE id >= 9931 AND id < 9940;
