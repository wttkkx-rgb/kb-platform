package com.itwangkai.kb.modules.kb.mapper;

import com.itwangkai.kb.modules.kb.dto.DocStatusCountRow;
import com.itwangkai.kb.modules.kb.dto.RetrievalAggRow;
import com.itwangkai.kb.modules.kb.dto.RetrievalTopQueryRow;
import com.itwangkai.kb.modules.kb.dto.RetrievalTrendRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * {@code §3.3.6} 统计看板的聚合查询。
 *
 * <p><b>为什么单独一个 Mapper，而不是塞进 KbInfoMapper</b>：这几个查询要读三张表
 * ——{@code kb_doc}（属 {@code modules/doc}）、{@code ai_retrieval_log}（属
 * {@code modules/internal}）、以及权限判定（属 {@code modules/perm}）。
 * 塞进哪个模块的 Mapper 都会让那个类同时依赖别的模块的表，看起来像它自己的数据。
 * 单独放一个"只读、只聚合"的 Mapper，依赖关系一眼可见。
 *
 * <p><b>归属说明</b>：这几个方法读的是别人的表，是当前阶段的权宜之计
 * （与 {@code KbInfoMapper#deleteSegmentsByKbId} 同样的处境 —— 那个方法读写的
 * {@code kb_doc_segment} 也属于将来的 {@code modules/doc}）。
 * 将来 {@code doc} 模块对外提供"按库统计文档状态"的服务方法之后，
 * {@link #countDocByStatus} 应该改成调它；日志那三个方法则等 {@code kb-ai} 建起来、
 * 日志量真的上来了再评估。现在拆会凭空多两层转发。
 *
 * <p><b>所有方法的 {@code kbIds} 参数都不能是空集合</b>：XML 里用的是
 * {@code kb_id IN (...)} 的 {@code <foreach>}，空集合会拼出 {@code IN ()}，
 * 那是 MySQL 的语法错误（不是"匹配零行"）。调用方必须先判空短路 ——
 * 这也顺带实现了"没有可见库就什么都查不到"的 fail-closed 语义。
 */
@Mapper
public interface KbStatsMapper {

    /**
     * 统计这批库的文档状态分布（{@code §3.3.6} 的 {@code docCoverage} 分子分母）。
     *
     * <p><b>只数未删除的文档</b>：{@code kb_doc} 是逻辑删除的表，
     * 漏掉 {@code deleted = 0} 会让覆盖率把已删文档算进分母，
     * 表现为"库里看着没文档，覆盖率却很低"。
     */
    DocStatusCountRow countDocByStatus(@Param("kbIds") List<Long> kbIds);

    /**
     * 时间窗口内的检索聚合（总数 / 命中数 / 拒答数 / 平均延迟）。
     *
     * <p>窗口是<b>半开区间</b> {@code [from, to)}，由服务层把"结束日期"换算成
     * 次日 0 点传入。用半开而不是 {@code <= to}，是为了避开
     * {@code DATETIME(3)} 上"最后一天的 23:59:59.999 算不算"这个经典问题
     * （写 {@code <= '2026-09-17'} 时 {@code '2026-09-17 10:00:00'} 反而落在窗口外，
     * 而写 {@code <= '2026-09-17 23:59:59.999'} 又会漏掉最后 1 毫秒）。
     */
    RetrievalAggRow selectAgg(@Param("kbIds") List<Long> kbIds,
                              @Param("from") LocalDateTime from,
                              @Param("to") LocalDateTime to);

    /**
     * 按天聚合（稀疏，只有真的有检索的日期）。补零在服务层做。
     */
    List<RetrievalTrendRow> selectTrend(@Param("kbIds") List<Long> kbIds,
                                        @Param("from") LocalDateTime from,
                                        @Param("to") LocalDateTime to);

    /**
     * 按问题聚合，取 Top N。
     *
     * @param limit 条数上限，由服务层固定传 {@code 20}（{@code §3.3.6} 的 "Top 20"）。
     *              做成参数而不是写死在 SQL 里，是为了测试能传一个小值构造边界。
     */
    List<RetrievalTopQueryRow> selectTopQueries(@Param("kbIds") List<Long> kbIds,
                                                @Param("from") LocalDateTime from,
                                                @Param("to") LocalDateTime to,
                                                @Param("limit") int limit);

    /**
     * 取延迟升序排在第 {@code offset} 位的那一个值（0 基），用于 nearest-rank 的 P95。
     *
     * <p><b>为什么要绕这么一下，而不是在 {@link #selectAgg} 里算 P95</b>：
     * <ul>
     *   <li>MySQL 8 <b>没有</b> {@code PERCENTILE_CONT} 这个聚合函数
     *       （它有 {@code PERCENT_RANK} / {@code CUME_DIST} / {@code NTILE} 这类窗口函数，
     *       但要凑出"第 k 个值"得写两层子查询）；</li>
     *   <li>H2 有 {@code PERCENTILE_CONT}，但那正是问题所在 —— 一个只在测试库上跑得通、
     *       真库上直接报语法错的 SQL，会让整套测试给出虚假的绿色；</li>
     *   <li>{@code LIMIT 1 OFFSET n} 是两边都稳的写法，代价只是要先知道 n，
     *       而 n 需要总数 —— 总数已经在 {@link #selectAgg} 里拿到了，不多一次查询。</li>
     * </ul>
     *
     * <p>排序键是 {@code (latency_ms, id)}。加 {@code id} 是为了<b>确定性</b>：
     * 只按 {@code latency_ms} 排序时，同分的那几行谁在前由数据库决定，
     * 于是同一个数据集可能给出两个不同的 P95 —— 这种"偶发不一致"最难查。
     *
     * <p>{@code offset} 越界时返回 {@code null}（没有那一行）。调用方必须自己把
     * offset 夹在 {@code [0, total-1]} 里，不要指望这里兜底。
     */
    Integer selectLatencyAtOffset(@Param("kbIds") List<Long> kbIds,
                                  @Param("from") LocalDateTime from,
                                  @Param("to") LocalDateTime to,
                                  @Param("offset") int offset);
}
