package com.itwangkai.kb.modules.kb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.kb.dto.KbListRow;
import com.itwangkai.kb.modules.kb.entity.KbInfo;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 知识库表 Mapper。单表增删改查用 {@link BaseMapper}，多表/聚合查询写在
 * {@code resources/mapper/KbInfoMapper.xml}（§5.2 的分工）。
 *
 * <p><b>为什么权限过滤用"传入 id 白名单"而不是在 SQL 里再做一次四路并集</b>：
 * §5.2 规定可见性判定只能有一个入口（{@code KbPermissionService}）。
 * 如果这条 SQL 自己再写一遍 {@code INTERNAL ∪ owner ∪ grant} 的规则，就有了第二个入口，
 * 以后授权规则一改（比如加"按标签授权"），漏改一处就会出现"列表里有、详情说无权"
 * 这类自相矛盾的故障，而且两边都"看起来对"。
 *
 * <p>代价是 id 白名单要走网络传进数据库。当前规模（几十~几百个库）完全没问题；
 * 真到了上万个可见库的量级，应该改成 {@code EXISTS} 子查询 + 视图，
 * 那时再收回这条取舍。
 */
@Mapper
public interface KbInfoMapper extends BaseMapper<KbInfo> {

    /**
     * 按条件统计条数。与 {@link #selectList} 共用同一个 where 片段，
     * 保证"翻页的条数"和"总数"永远对得上。
     *
     * <p><b>{@code ids} 不能是空集合</b>：会拼出 {@code IN ()} 这种非法 SQL。
     * 调用方（Service）必须先判空并直接返回空页。
     */
    long countList(@Param("ids") List<Long> ids,
                   @Param("keyword") String keyword,
                   @Param("visibility") String visibility);

    /**
     * 分页查询列表行（含文档/切片统计）。
     *
     * <p>分页用显式 {@code limit/offset}，不让 MyBatis-Plus 的拦截器改写这条 SQL ——
     * 它的 count 优化靠 JSqlParser 把 select 列表替换成 {@code COUNT(*)}，
     * 而这里 select 列表里带着标量子查询，改写结果不一定还是想要的那个；
     * 与其赌它，不如把两条 SQL 都自己写清楚（count 见 {@link #countList}）。
     *
     * @param ids        可见知识库 ID 白名单，<b>不可为空</b>
     * @param keyword    名称/描述模糊，可空
     * @param visibility 可见性过滤，可空
     * @param limit      每页条数
     * @param offset     偏移量 = (pageNum - 1) * pageSize
     */
    List<KbListRow> selectList(@Param("ids") List<Long> ids,
                               @Param("keyword") String keyword,
                               @Param("visibility") String visibility,
                               @Param("limit") int limit,
                               @Param("offset") int offset);

    /**
     * 按 ID 查一行（含统计）。不存在或已逻辑删除时返回 {@code null}。
     */
    KbListRow selectRowById(@Param("id") Long id);

    /**
     * 统计某个库的文档数（不含已逻辑删除的）。
     *
     * <p>删除前的"库里还有没有文档"判定用它。也可以复用 {@link #selectRowById}
     * 那一行里的 docCount，但那个查询还带了三个标量子查询和一次 join，
     * 只为拿一个计数不值得。
     */
    long countDocs(@Param("kbId") Long kbId);

    /**
     * 物理删除某个库下的切片元数据行。{@code force=true} 删库时用。
     *
     * <p><b>这里是物理删除，不是逻辑删除</b>，而且没走 MyBatis-Plus 的逻辑删除机制
     * （手写 SQL 不会自动带 {@code deleted} 条件）。理由：{@code force} 的语义是
     * "库都没了，切片元数据留着没有任何用途"，而切片行是这几张表里唯一会
     * 长到十万级的；软删只会让它一直堆着。审计需要的是 {@code kb_info} 与
     * {@code kb_doc} 的记录（那两个走逻辑删除），切片正文本来就在向量库里。
     *
     * <p><b>归属待迁移</b>：{@code kb_doc} / {@code kb_doc_segment} 属于将来的
     * {@code modules/doc}。现在放在这里是因为那个模块还没落地，而 {@code force}
     * 删库必须真的删干净。{@code modules/doc} 建起来之后，这两个方法应该搬过去，
     * 由它对外提供"按库级联删除"的服务方法，这里改成调它的 Service（§5.3 R2）。
     */
    int deleteSegmentsByKbId(@Param("kbId") Long kbId);

    /**
     * <b>逻辑</b>删除某个库下的文档元数据行。说明同 {@link #deleteSegmentsByKbId}。
     *
     * <p>和切片不一样，文档元数据走逻辑删除：它记录了"谁在什么时候传了什么文件"，
     * 库删了之后仍可能有审计价值；而且它行数少（一个库几十到几千行），
     * 没有非删不可的压力。
     */
    int logicDeleteDocsByKbId(@Param("kbId") Long kbId);
}
