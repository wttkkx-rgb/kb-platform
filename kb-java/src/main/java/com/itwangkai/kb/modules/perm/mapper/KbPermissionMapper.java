package com.itwangkai.kb.modules.perm.mapper;

import com.itwangkai.kb.modules.perm.dto.KbPermLevelRow;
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

    /**
     * 判定某个用户对某个知识库是否有<b>指定级别</b>的权限。
     *
     * <p>参数看起来多，但这是刻意的：<b>权限规则只能有这一处实现</b>。
     * 如果给 READ / WRITE / MANAGE 各写一条 SQL，规则一改（比如以后加"按标签授权"）
     * 就得改三处，漏一处就出现"列表里有、点进去说无权"这类自相矛盾的故障，
     * 而且每条 SQL 单独看都"挺对"。
     *
     * <p>级别之间的包含关系（MANAGE ⊃ WRITE ⊃ READ）<b>在 Java 侧算</b>，
     * 不在 SQL 里写 {@code perm_level >= '...'} —— 字符串没法比大小，
     * 靠 'M' &gt; 'R' 这种字母顺序是碰巧对，改个枚举值就崩。
     *
     * @param levels         算作"满足"的权限级别集合，由 Java 按级别包含关系算好传入
     * @param includeInternal {@code visibility = 'INTERNAL'} 是否算满足。
     *                        注意：INTERNAL 只能算作满足 READ，<b>绝不能算作满足 MANAGE</b> ——
     *                        否则全公司每个人都能给这个库加授权、把它删掉。
     */
    boolean hasPermission(@Param("kbId") Long kbId,
                          @Param("userId") Long userId,
                          @Param("deptId") Long deptId,
                          @Param("ancestorDeptIds") List<Long> ancestorDeptIds,
                          @Param("levels") List<String> levels,
                          @Param("includeInternal") boolean includeInternal);

    /**
     * 批量取「当前用户对这些库分别命中哪些授权级别」。
     *
     * <p><b>存在的理由是列表页不能 N+1</b>：{@code GET /api/kb} 的每一行都要告诉前端
     * "我对这个库是什么权限"（好决定编辑/删除/授权按钮显示不显示），
     * 一页 10 行就是 10 次 {@link #hasPermission} —— 还不能只用一次，
     * 因为"最高级别"要按 MANAGE→WRITE→READ 依次问下去。
     *
     * <p>返回的是**原始行**而不是"最终级别"，一个库可能有多行（用户授权 + 部门授权同时命中）。
     * 级别的高低比较由 {@code KbPermissionServiceImpl} 做，理由见
     * {@code KbPermLevelRow} 的类注释（一句话：{@code MAX(perm_level)}
     * 会把 {@code 'WRITE'} 判成比 {@code 'MANAGE'} 大）。
     *
     * <p>查询范围<b>必须由调用方收窄到"当前这一页的 ID"</b>，不要传全量可见库 ——
     * 传全量的话，一个能看见 5000 个库的用户翻到第 1 页也要拉 5000 行的授权。
     *
     * @param kbIds 要查的知识库 ID（空集合时调用方应当提前返回，别进来 ——
     *              空集合会拼出 {@code IN ()}，MySQL 语法错误）
     * @return 每个 kb 至少一行；没有任何授权命中的库也会有一行（{@code permLevel} 为 null）
     */
    List<KbPermLevelRow> selectPermLevels(@Param("userId") Long userId,
                                          @Param("deptId") Long deptId,
                                          @Param("ancestorDeptIds") List<Long> ancestorDeptIds,
                                          @Param("kbIds") List<Long> kbIds);
}
