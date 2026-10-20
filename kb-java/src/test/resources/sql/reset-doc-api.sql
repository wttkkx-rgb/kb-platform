-- =============================================================================
-- reset-doc-api.sql —— modules/doc 的 /api/doc 五个接口，每个方法前把现场摆回初始态
--
-- 【为什么需要它】
-- 这批用例是**改状态**的：删除会把行标成 deleted=1、重建索引会把状态推回 PENDING
-- 并把 chunk_count 清零。H2 内存库在整个测试 JVM 里是共享的（同一个 profile →
-- 同一个 Spring 上下文 → 同一个 kbdemo 库），用例顺序又不保证，
-- 所以每个方法前必须自己把靶子摆回来。同 reset-kb-grant.sql / reset-doc-callback.sql。
--
-- 【为什么是 DELETE + INSERT，不是 DROP + CREATE】
-- 同前两个脚本：DROP 会让 Hikari 池里缓存的 PreparedStatement 指向已删掉的表。
--
-- 【为什么这次挂在**真实存在的**知识库上（与回调脚本的 9099 不同）】
-- 回调那几个接口走共享密钥、不判权限，所以能挂在悬空 kb_id 上。
-- /api/doc 的每个接口都要按库判 READ / WRITE，文档必须挂在一个
-- **真的会出现在 accessibleKbIds 里**的库上，否则一条权限断言都跑不起来。
--
--   9002 研发内部库  owner=zhangsan(2)          → zhangsan 有 MANAGE，可读可写
--   9004 部门共享库  grant DEPT 1000 READ(含子部门) → zhangsan 只有 READ，写应当 403
--   9003 人事私有库  owner=lisi(3)              → zhangsan 完全看不见
--
-- 【id 段：9820~9829 文档 / 9830~9839 切片】
-- 9xxx 段的既成瓜分见 reset-doc-callback.sql 的文件头。这里追加：
--   9820~9829 本脚本独占用例文档，9830~9839 本脚本独占切片。
-- KbCrudWebTest 的级联用例用 doc 9801 / segment 9901，回调用它自己的 981x —— 都不重叠。
-- 清理严格限定在这两段里，不动别人一行。
--
-- 【为什么 9820 特意填了一整套可选字段】
-- 详情接口是**按位置传参**拼出来的（DocConverter#toDetailVO 有 19 个参数），
-- 两个 Integer、两个时间串类型相同，写反顺序编译器不报错。
-- 所以每个字段都给一个**互不相同**的值，让顺序错位能在断言里立刻暴露。
--
-- 【known gap：H2 的 ON UPDATE 不保证生效】
-- 批量 UPDATE 之后 updated_at 会不会往前走，不在本套断言里 —— 由真库脚本验。
-- 本脚本显式写入 created_at / updated_at，是为了让三种排序有确定的、互不相同的依据。
-- =============================================================================

DELETE FROM kb_doc_segment WHERE doc_id >= 9820 AND doc_id < 9830;
DELETE FROM kb_doc WHERE id >= 9820 AND id < 9830;

INSERT INTO kb_doc (id, kb_id, dept_id, oss_key, title, file_name, file_type, file_size, status,
                    chunk_count, index_version, error_message, page_count, ocr, heading_path_count,
                    tags, extra_meta, uploaded_by, created_at, updated_at)
VALUES
    -- 详情靶子：可选字段全给，值两两不同（creation 2026-01-03 / update 2026-01-06 / size 300）
    -- dept_id / oss_key 也是 2026-10-19 补的：reindex 现在真的会投递，两个缺一不可 ——
    -- 缺 dept_id 会被拒（"早期版本上传的，请重新上传"），缺 oss_key 也会被拒（源文件不可读）。
    (9820, 9002, 1001, 'docapi/contract.pdf', 'DOCAPI-合同模板', 'contract.pdf', 'pdf',  300,
     'READY',   5, 1, NULL, 12, 1, 7, 'a,b', '{"k":1}', 2,
     '2026-01-03 10:00:00', '2026-01-06 10:00:00'),
    -- 三种排序的三个基准：created_at 递增 9821 < 9822 < 9820，file_size 递增 9821 < 9822 < 9820，
    -- 而 updated_at 的次序刻意**与 created_at 不同**（9822 < 9821 < 9820），
    -- 否则"排序字段真的被用上了"和"降级成了 created_at"两种情况会给出同一个结果。
    (9821, 9002, 1001, NULL, 'DOCAPI-报销说明', 'expense.md',   'md',   100,
     'READY',   2, 1, NULL, NULL, 0, 0, NULL, NULL, 2,
     '2026-01-01 10:00:00', '2026-01-05 10:00:00'),
    (9822, 9002, 1001, NULL, 'DOCAPI-考勤制度', 'attend.docx',  'docx', 200,
     'READY',   3, 1, NULL, NULL, 0, 0, NULL, NULL, 2,
     '2026-01-02 10:00:00', '2026-01-04 10:00:00'),
    -- FAILED 靶子：用来验 status 过滤、errorMessage 下发、以及"终态可以删/可以重建"
    (9823, 9002, 1001, 'docapi/broken.txt', 'DOCAPI-损坏文件', 'broken.txt',   'txt',  500,
     'FAILED',  0, 1, '解析失败：文件损坏', NULL, 0, 0, NULL, NULL, 2,
     '2026-01-04 10:00:00', '2026-01-04 10:00:00'),
    -- PENDING 靶子：非终态，删除 / 重建都必须被 30003 拦下
    (9824, 9002, 1001, NULL, 'DOCAPI-排队中的',  'queued.pdf',  'pdf',  400,
     'PENDING', 0, 1, NULL, NULL, 0, 0, NULL, NULL, 2,
     '2026-01-05 10:00:00', '2026-01-05 10:00:00'),
    -- 只读库靶子：zhangsan 对 9004 只有 READ（DEPT 1000 授权含子部门），写操作必须 403
    (9825, 9004, 1003, NULL, 'DOCAPI-只读库文档', 'readonly.pdf', 'pdf', 600,
     'READY',   1, 1, NULL, NULL, 0, 0, NULL, NULL, 3,
     '2026-01-06 10:00:00', '2026-01-06 10:00:00'),
    -- 不可见靶子：挂在 lisi 的私有库 9003 上，zhangsan 的列表里一行都不该出现它
    (9826, 9003, 1001, NULL, 'DOCAPI-看不见的',  'hidden.pdf',  'pdf',  700,
     'READY',   1, 1, NULL, NULL, 0, 0, NULL, NULL, 3,
     '2026-01-07 10:00:00', '2026-01-07 10:00:00');

-- 切片：9820 挂两条用来验"重建索引清空旧切片元数据"；9823 挂一条用来验"删除物理清切片"
INSERT INTO kb_doc_segment (id, doc_id, kb_id, chunk_index, heading_path, index_version) VALUES
    (9830, 9820, 9002, 0, '合同模板 > 一、甲方', 1),
    (9831, 9820, 9002, 1, '合同模板 > 二、乙方', 1),
    (9833, 9823, 9002, 0, '损坏文件 > 残片',     1);
