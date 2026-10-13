package com.itwangkai.kb.modules.kb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.kb.dto.KbGrantRow;
import com.itwangkai.kb.modules.kb.entity.KbGrant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 知识库授权表 Mapper（{@code kb_grant}，文档 §3.4）。
 *
 * <p><b>所有语句都显式写 {@code deleted = 0}。</b> 手写 SQL（含 XML）不会自动带
 * MyBatis-Plus 的全局逻辑删除条件，漏一个就会把"已取消的授权"当成有效授权算进去 ——
 * 表现为"明明删掉了，那个人还是能看这个库"，而且列表里又看不到那条记录。
 * 这类不一致比直接报错难查得多。
 *
 * <p>查询走 XML（{@code resources/mapper/KbGrantMapper.xml}）而不是注解：
 * 列表要拼 {@code LIMIT/OFFSET} 和可选的 {@code subjectType} 条件，
 * 写在注解里只能靠字符串相加，条件一多就看不出拼对没有。
 */
@Mapper
public interface KbGrantMapper extends BaseMapper<KbGrant> {

    /**
     * 逻辑作废某个库的全部授权记录（全量覆盖与删库级联都用它）。
     *
     * <p>用 {@code UPDATE ... SET deleted = 1} 而不是物理删除：
     * 授权变更是要能追溯的（"谁在什么时候把某部门加进来的、又是谁换掉的"），
     * 而且这张表行数不大。更新条件里显式写 {@code deleted = 0}，
     * 已经作废的行不重复更新（否则 {@code updated_at} 会被无意义地刷一遍）。
     */
    int logicDeleteByKbId(@Param("kbId") Long kbId);

    /**
     * 逻辑作废<b>一条</b>授权记录（{@code DELETE /api/kb/{id}/authorize/{grantId}}）。
     *
     * <p><b>必须同时按 {@code kbId} 和 {@code id} 限定</b>，不能只按 {@code id}。
     * 只按 id 的话，一个能管 A 库的人拿 B 库的 grantId 来调 A 库的路径，
     * 就能把 B 库的授权删掉 —— 越权。带上 {@code kbId} 之后，
     * "这条授权不属于这个库"自然变成"更新了 0 行"，Service 据此返回 10004。
     *
     * @return 实际更新的行数；0 表示该库下没有这条有效授权
     */
    int logicDeleteById(@Param("kbId") Long kbId, @Param("id") Long id);

    /**
     * 取某个库<b>当前有效</b>的全部授权记录，供批量授权做重复判定。
     *
     * <p>为什么是一次全取而不是每条授权去查一次：文档 §3.4.1 一次最多 200 条，
     * 逐条查就是 200 次往返。而单个库的授权条数天然很小（就那几个人/部门），
     * 一次拉回来在内存里比对更划算，也更容易看出"同一批里自己重复"的情况。
     */
    List<KbGrant> selectActiveByKbId(@Param("kbId") Long kbId);

    /** 授权列表总数。与 {@link #selectList} 共用同一段 where，避免两者条件写歪 */
    long countList(@Param("kbId") Long kbId, @Param("subjectType") String subjectType);

    /**
     * 授权列表分页。
     *
     * <p>用显式 {@code LIMIT/OFFSET} 而不是 MyBatis-Plus 的 {@code Page}：
     * 这里的 select 是手写 XML，交给分页拦截器的话它会去解析并改写 SQL，
     * 而 hand-written 语句没必要冒这个险 —— 和 {@code KbInfoMapper} 的做法一致。
     *
     * <p>排序 {@code granted_at DESC, id DESC}：{@code id} 那个兜底不能省，
     * 否则同一毫秒内授权的一批记录在翻页时顺序不稳定，会重复或漏行。
     */
    List<KbGrantRow> selectList(@Param("kbId") Long kbId,
                               @Param("subjectType") String subjectType,
                               @Param("limit") int limit,
                               @Param("offset") int offset);
}
