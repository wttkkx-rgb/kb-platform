-- =============================================================================
-- V4__add_kb_id_to_retrieval_log.sql
-- 给 ai_retrieval_log 补一列 kb_id，让 §3.3.6 的统计看板能「按库」聚合。
--
-- 【为什么必须新增这一列，而不是"用 segment_ids 反查"】
--   V1 建表时 ai_retrieval_log 只有 trace_id / session_id / message_id / question …，
--   没有一处记着"这次检索覆盖的是哪个知识库"。想按库统计，唯一能走的路是拿
--   segment_ids（命中片段 ID 数组）去 kb_doc_segment 反查 kb_id。这条路是错的：
--     * **没命中的检索反查不出来**。hit=0 时 segment_ids 就是 NULL（见 #37 的
--       RetrievalLogServiceImpl），而那些恰恰是最要看的 bad case。它们会被
--       整批算进"分母之外"，rejectRate 被系统性低估。
--     * **片段会被清掉**。删库走 force 时 kb_doc_segment 是**物理删除**
--       （见 KbInfoMapper#deleteSegmentsByKbId），历史日志就此失去归属。
--     * 一次检索可以跨多个库，反查出来的 kb_id 是个集合，没法回答
--       "这个库被问了多少次"。
--   所以归属信息必须在**写日志的那一刻**就记下来 —— 那时的上下文里它是已知的。
--   这条取舍 2026-10-15 由用户拍板选「加列」，记在《跨服务契约待定项》的 ③。
--
-- 【为什么允许 NULL】
--   * 历史行（本次迁移之前的日志）没有值，DDL 上加 NOT NULL 会直接失败；
--   * 检索调试（§3.6.6）在会话之外也能发起，Python 侧未必知道"这属于哪个库"；
--   * 一次检索覆盖多个库时，Python 侧传哪个都可以是不对的。
--   代价写在明处：**kb_id 为 NULL 的日志不计入任何按库统计**（SQL 里
--   `kb_id IN (...)` 天然排除 NULL）。宁可漏统计，也不去猜一个库名塞进去 ——
--   猜错的结果是"某个库的命中率被别的库的检索污染"，那比少几行更难发现。
--
-- 【kb_id 的类型为什么是 BIGINT 而不是 VARCHAR】
--   §3.7.2 的字段表把 sessionId / messageId 标成 string，而列是 BIGINT，
--   服务层做宽容转换（见 RetrievalLogReq 的类注释）。kbId 走同一条路：
--   Python 传 string（雪花 ID 超出 JS 安全整数范围，两边约定用字符串传），
--   这里落 BIGINT。**不建外键** —— 这条链路是 append-only 的日志，
--   一条日志不该因为"那个库刚好被删了"而写不进去。
--
-- 【复合索引为什么是 (kb_id, created_at) 而不是反序】
--   统计的查询形状永远是「WHERE kb_id IN (...) AND created_at >= ? AND created_at < ?」，
--   先等值后范围，索引列顺序就照这个来。反过来 (created_at, kb_id) 也能用上，
--   但范围列在前时 kb_id 的过滤只能当索引下推的过滤条件，扫的行更多。
--   原有的 idx_created 保留不动 —— §6 让它服务"全站按时间的日趋势"，
--   和这个"按库"的用途不重叠。
--
-- 【本迁移不改任何已有语句】
--   §5.2：已应用的迁移只能加不能改（改了 checksum → 下次启动 validate-on-migrate 直接失败）。
--   所以 V1 保持原样，这里只做 ALTER。
--
-- 【真库执行前的实况】2026-10-15 查过：ai_retrieval_log 在真实库 kb_platform 里是 0 行
--   （本表目前唯一的写入方 #37 回调还没有调用方 —— kb-ai 尚未建）。所以这一句
--   ALTER 在真库上不到一秒；将来有数据了也只是加一个 NULL 列 + 一次索引构建。
-- =============================================================================

ALTER TABLE ai_retrieval_log
    ADD COLUMN kb_id BIGINT NULL
        COMMENT '所属知识库 → kb_info.id（本次检索覆盖的库）；NULL = 未上报/跨库/历史行，不计入按库统计'
        AFTER trace_id,
    ADD KEY idx_kb_created (kb_id, created_at)
        COMMENT '§3.3.6 统计看板：按库 + 时间范围聚合（等值在前、范围在后）';
