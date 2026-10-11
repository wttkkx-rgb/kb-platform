package com.itwangkai.kb.modules.perm.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 可见性判定相关的查询。
 *
 * <p>这是企业场景的命门，属于文档 §5.2 里"复杂多表查询"的范畴，所以 SQL 写在
 * {@code resources/mapper/KbPermissionMapper.xml} 而不是注解里。
 *
 * <p><b>为什么放在 {@code modules/perm} 而不是 {@code security/}</b>：
 * 文档把 {@code KbPermissionEvaluator} 规划在 {@code security/}，而它需要读库。
 * 按 §5.2 的规则，能读库的只有各模块自己的 {@code mapper}，{@code security} 层不应该
 * 直接持有 mapper。所以判定逻辑落在 {@code modules/perm/service}，将来
 * {@code security/KbPermissionEvaluator} 只做一个薄的委托入口 —— 这样
 * "权限判定只有一个入口"这条规则照样成立，同时不破坏分层。
 */
@Mapper
public interface KbPermissionMapper {

    /**
     * 查某个用户能访问的知识库 ID 集合。
     *
     * <p>四路并集（与文档 §3.3.2「部门授权 ∪ 用户授权 ∪ INTERNAL」一致）：
     * <ol>
     *   <li>{@code visibility = 'INTERNAL'}：全公司可读</li>
     *   <li>{@code owner_id = 当前用户}：自己建的库</li>
     *   <li>{@code kb_grant} 里主体是该用户的记录</li>
     *   <li>{@code kb_grant} 里主体是该用户所在部门（或祖先部门且 {@code include_sub_dept = 1}）的记录</li>
     * </ol>
     *
     * <p><b>关于第 2 条</b>：文档 §3.3.2 只写了「部门授权 ∪ 用户授权 ∪ INTERNAL」，
     * 没提创建人。但如果不算创建人，一个用户建了 PRIVATE 库之后自己都看不到它，
     * 逻辑上说不通（§3.3.4 编辑要求 MANAGE 权限，创建人显然应当具备）。
     * 这里按"创建人等价于 MANAGE"处理，属于对文档的合理补充，不是随意放宽。
     *
     * @param userId          当前用户 ID
     * @param deptId          当前用户所属部门；为 {@code null} 时跳过全部部门级判定
     * @param ancestorDeptIds 当前用户部门的<b>严格祖先</b>部门 ID 列表（不含自身）。
     *                        只有这些部门上的授权<b>且</b> {@code include_sub_dept = 1} 才算覆盖到该用户。
     *                        传空集合表示没有祖先。
     * @return 可访问的知识库 ID 列表（升序、已去重）
     */
    List<Long> selectAccessibleKbIds(@Param("userId") Long userId,
                                     @Param("deptId") Long deptId,
                                     @Param("ancestorDeptIds") List<Long> ancestorDeptIds);
}
