-- =============================================================================
-- reset-chat-api.sql —— ChatApiWebTest 每个方法前的现场重置
--
-- 【为什么需要重置】
--   用例会改数据：删除会话（两条表都变 deleted）、创建会话（多出新行）。
--   同一个 JVM 里所有 @SpringBootTest 共用 kbdemo 内存库，不重置就会出现
--   "上一个用例删掉的东西，这个用例以为是有的"。
--
-- 【为什么这里是整表清空，而 reset-doc-api.sql 是按 id 段删】
--   因为"创建会话"这个用例产生的行拿不到固定 ID —— 主键由雪花算法生成（约 19 位），
--   不可能落进任何预先划好的小段里。按段清理会漏掉那些行，下一轮 countByUser 就多算了。
--   chat_session / chat_message 这两张表**由本测试类独占**（全项目再没有第二个地方
--   读写它们），所以清空整表是安全且唯一可靠的写法。
--   kb_doc 不一样：它是共享的（KbCrudWebTest 也在数 9002 的文档数），所以那边必须按段清。
--
-- 【ID 段】会话 9841~9845，消息 9851~9856。与既有段不重叠：
--   9001~9004 种子知识库 / 9501 种子授权 / 9601~9602 种子文档 / 9701~9703 种子切片 /
--   9820~9829 文档接口 / 9830~9839 文档接口的切片。
--
-- 【刻意造出来的三处"不一致"，每处都对着一条断言】
--   1) 9842 是"刚建、还没提问"的会话：last_message_at 为 NULL，但 created_at 排在中间。
--      → 钉住 ORDER BY 里的 COALESCE：它必须按 02-04 参与排序，而不是被 NULL 顶到最后。
--   2) 9844 属于 lisi、9845 是软删过的（且时间最新）。两个都"更该排在前面"，
--      → 只要归属过滤或 deleted 过滤少一处，列表第一条就会变成它们。
--   3) 9854 是软删掉的消息、且挂在一个"活着的"会话 9841 上；9855 挂在一个已删会话上。
--      → 钉住子查询里的 deleted = 0（数 messageCount）和 selectBySession 里的那一份。
--
-- 【本文件证不了的事】
--   chat_session.updated_at 的 ON UPDATE CURRENT_TIMESTAMP(3) —— H2 对它的支持和 MySQL
--   不一致（schema-kbdemo.sql 里那一列故意没带 ON UPDATE）。"删会话之后 updated_at
--   有没有往前走"由 tools/verify/chat_api.py 在真库上验。
-- =============================================================================

DELETE FROM chat_message;
DELETE FROM chat_session;

-- ===== 会话 =====
-- 用户：1 admin / 2 zhangsan / 3 lisi（见 schema-kbdemo.sql 的种子）
INSERT INTO chat_session (id, user_id, title, kb_ids, last_message_at, created_at, deleted) VALUES
    (9841, 2, 'CHATAPI 一号',            '["9002","9004"]', '2026-02-05 10:00:00', '2026-02-01 10:00:00', 0),
    (9842, 2, 'CHATAPI 二号没有消息',     NULL,              NULL,                  '2026-02-04 10:00:00', 0),
    (9843, 2, 'CHATAPI 三号',            NULL,              '2026-02-03 10:00:00', '2026-02-02 10:00:00', 0),
    (9844, 3, 'CHATAPI 别人的会话',       NULL,              NULL,                  '2026-02-06 10:00:00', 0),
    (9845, 2, 'CHATAPI 已删除的会话',     NULL,              '2026-02-07 10:00:00', '2026-02-07 10:00:00', 1);

-- ===== 消息 =====
-- 9842 一条都没有（钉住 messageCount = 0 与 lastMessageAt = null）
INSERT INTO chat_message (id, session_id, role, content, citations, latency_ms, rejected, created_at, deleted) VALUES
    (9851, 9841, 'user',      '年假怎么计算？', NULL, NULL, 0, '2026-02-05 09:00:00', 0),
    (9852, 9841, 'assistant', '按员工手册，年假按工龄计算。',
     '[{"index":1,"docId":"9002","docTitle":"研发规范 v1","headingPath":"研发规范 > 一、分支策略","pageNo":3,"segmentId":"9701","snippet":"满一年五天"}]',
     2410, 0, '2026-02-05 09:01:00', 0),
    (9853, 9843, 'user',      '报销流程？', NULL, NULL, 0, '2026-02-03 09:00:00', 0),
    (9854, 9841, 'assistant', '这条消息已经被删掉了', NULL, 100, 0, '2026-02-05 09:02:00', 1),
    (9855, 9845, 'user',      '已删会话里的消息', NULL, NULL, 0, '2026-02-07 09:00:00', 0),
    (9856, 9843, 'assistant', '未找到相关依据', NULL, 860, 1, '2026-02-03 09:01:00', 0);
