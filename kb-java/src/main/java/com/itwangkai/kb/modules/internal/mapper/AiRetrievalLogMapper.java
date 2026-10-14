package com.itwangkai.kb.modules.internal.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.internal.entity.AiRetrievalLog;
import org.apache.ibatis.annotations.Mapper;

/**
 * 检索日志 Mapper（{@code ai_retrieval_log}）。
 *
 * <p><b>故意不写任何方法。</b>这张表的写入是一次 {@code INSERT}，MyBatis-Plus 的
 * {@code insert} 就够了；聚合查询（{@code /api/kb/stats} 的覆盖率 / 命中率 / 拒答率 / 延迟）
 * 属于 Step 5，等真正开始写那些 SQL 时再加，那时才知道要按什么维度分页。
 * §5.2 也写了"简单 CRUD 不落 XML"，先加一个用不上的 {@code countAll} 只会变成
 * "看起来有人用过、其实没人用"的死代码。
 *
 * <p>没有 {@code deleted} 列，所以这张表的语句不需要逻辑删除条件 —— 唯一的例外是
 * 将来做数据清理时按 {@code created_at} 批量删，那要有意为之（日志保留策略），
 * 不是"顺手加个 deleted"。
 */
@Mapper
public interface AiRetrievalLogMapper extends BaseMapper<AiRetrievalLog> {
}
