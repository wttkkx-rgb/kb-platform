package com.itwangkai.kb.modules.doc.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 文档元数据 Mapper（{@code kb_doc}）。
 *
 * <p>简单 CRUD 走 MyBatis-Plus 自带的（它们会自动带 {@code deleted = 0} 的逻辑删除条件）；
 * <b>只有那一条"条件更新状态"值得手写</b>，理由见 {@link #applyStatus}。
 */
@Mapper
public interface KbDocMapper extends BaseMapper<KbDoc> {

    /**
     * 状态机的唯一落库语句：把文档从 {@code expectStatus} 推到 {@code status}。
     *
     * <p><b>为什么不用 {@code updateById(entity)}</b>：
     * <ol>
     *   <li><b>它会写回不该写的列。</b>实体的 {@code updatedAt} 是从库里查出来的旧值，
     *       {@code updateById} 会把它塞进 SET，MySQL 的
     *       {@code ON UPDATE CURRENT_TIMESTAMP(3)} 于是永不触发 —— 表现是"状态改了、
     *       更新时间没动"，而列表默认按 {@code updated_at} 倒序，刚处理的文档会沉到底部。
     *       手写语句只列真正要改的三列，{@code updated_at} 留给数据库。</li>
     *   <li><b>它没法做条件更新。</b>两个回调并发到达时（{@code PARSING} 与
     *       {@code EMBEDDING} 乱序），"读出来 → 判状态 → 写回去"之间没有任何保护，
     *       后写的会把先写的覆盖掉。这里的 WHERE 带上期望状态与期望版本，
     *       抢输的那条更新 0 行，Service 据此回报"没生效"。</li>
     * </ol>
     *
     * <p><b>WHERE 里三个条件都不能少</b>：{@code id} 定位行、
     * {@code deleted = 0} 是手写 SQL 不会自动带的逻辑删除条件（漏了会把已删文档复活）、
     * {@code status}/{@code index_version} 是乐观锁。
     *
     * <p>{@code error_message} <b>无条件覆盖</b>（而不是 {@code <if>} 判空）：
     * 从 {@code FAILED} 之外的状态成功推进时，必须把上一次的失败原因清掉，
     * 否则前端会看到一个 {@code READY} 的文档挂着"解析失败：xxx"。
     * {@code chunk_count} 相反，用 {@code <if>} —— 回调不带这个字段时表示"这次没报数"，
     * 不是"切片数是 0"，写成 0 会把已经攒起来的进度抹掉。
     *
     * @param id                 文档 ID
     * @param expectStatus       期望的当前状态（乐观锁）
     * @param expectIndexVersion 期望的当前索引版本（乐观锁）
     * @param status             目标状态（{@code DocStatus} 的名字）
     * @param chunkCount         已完成切片数；{@code null} = 本次不改
     * @param errorMessage       失败原因；非 FAILED 时传 {@code null} 以清空
     * @return 实际更新行数。<b>0 表示没更新成功</b>（状态或版本已被别人改走、或文档已删），
     *         调用方不能当成功处理
     */
    int applyStatus(@Param("id") Long id,
                    @Param("expectStatus") String expectStatus,
                    @Param("expectIndexVersion") Integer expectIndexVersion,
                    @Param("status") String status,
                    @Param("chunkCount") Integer chunkCount,
                    @Param("errorMessage") String errorMessage);
}
