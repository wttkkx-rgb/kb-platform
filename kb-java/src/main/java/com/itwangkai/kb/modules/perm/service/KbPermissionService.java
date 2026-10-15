package com.itwangkai.kb.modules.perm.service;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 知识库可见性判定。文档 §5.2 把这条列为<b>全站唯一入口</b>：
 * 「{@code KbPermissionEvaluator} 是可见性判定的唯一入口，任何模块不得自行拼 SQL 判权限」。
 *
 * <p>本服务是那条规则在 {@code modules} 层的落点（读库属于 modules 的职责，
 * {@code security} 层不持有 Mapper）。将来 {@code security/KbPermissionEvaluator}
 * 只做一层薄委托，保证"只有一个入口"这条规则不被绕过。
 *
 * <p><b>为什么权限过滤必须落在向量层而不是 Java 层</b>：文档 §4.2 有硬性要求 ——
 * 检索时的 {@code deptId} 过滤要在向量库里做（{@code dept_id in [...]}）。
 * 先全量检索、再在 Java 里把无权的片段过滤掉，看起来结果一样，
 * 但那些片段<b>已经被取出来了</b>，日志、缓存、模型上下文里都可能留下痕迹 —— 已经泄漏了。
 * 所以这里算出来的 {@code deptIds}/{@code kbIds} 是要<b>传给 Python 的过滤条件</b>，
 * 不是用来在 Java 侧事后筛选的。
 */
public interface KbPermissionService {

    /**
     * 当前用户可访问的知识库 ID 集合。
     *
     * @param user 登录人；为 {@code null} 时返回空列表（未登录看不到任何库）
     * @return 知识库 ID 列表，升序
     */
    List<Long> accessibleKbIds(LoginUser user);

    /**
     * 当前用户**用于向量层过滤**的部门集合 = 自身部门 + 全部严格祖先。
     *
     * <p>这是 §4.2「权限过滤必须落在向量检索层（{@code dept_id in [...]}）」在 Java 侧的输入。
     * 它<b>不是</b>朴素意义上的"我能看到哪些部门的文档"，而是"哪些部门上的授权会覆盖到我"。
     *
     * <p><b>为什么是"自身 + 祖先"而不是"自身 + 后代"</b>：{@code kb_grant.include_sub_dept}
     * 的语义（已在 {@code KbPermissionMapper.xml#grantSubjectMatch} 里实现并有测试）是
     * 「挂在<b>祖先</b>部门上的授权，{@code include_sub_dept = 1} 时覆盖到下级部门的用户」。
     * 授权挂在 X 上时，可读范围是 X 的整棵子树；子树里的用户 Y 要判"这条授权覆盖不覆盖我"，
     * 问的就是"X 在不在我的祖先链上"。方向反了的话，子部门用户的检索会被**整体过滤成空**，
     * 表现为"知识库看得见、问什么都答不出依据"——比报错更难查。
     *
     * <p><b>它是"粗粒度第二层"，精确闸门仍是 {@link #accessibleKbIds}。</b>
     * {@code kbIds} 逐库判定，能表达 USER 级授权、{@code include_sub_dept = 0} 这类精细规则，
     * 是权威；本方法只做部门维度粗筛，对 USER 级授权是<b>盲的</b>（直接授给某人的库，
     * 这里找不到对应部门）。所以两个集合必须**同时**传给 Python，且那边的过滤要取并集口径。
     *
     * <p><b>空集合不是"不过滤"</b>：调用方拿到空列表必须直接短路返回空结果，
     * 不能把它当"没有限制"传下去 —— 那等于放开全部部门。
     *
     * @param user 登录人；为 {@code null} 或没有部门时返回空列表
     * @return 部门 ID 列表，<b>自身在前</b>，祖先由近到远；无部门时为空列表
     */
    List<Long> accessibleDeptIds(LoginUser user);

    /**
     * 对某个库是否有 <b>READ 及以上</b>权限（能看详情、能检索里面的内容）。
     *
     * <p>命中条件：创建人本人，或该库 {@code visibility = INTERNAL}，
     * 或存在一条覆盖到本人的授权（{@code READ / WRITE / MANAGE} 任一）。
     *
     * <p>库不存在 / 已删除 / 无权，都返回 {@code false} —— 这个方法只回答"有没有权限"，
     * "存不存在"由调用方单独判，因为两者对应的业务码不同（10003 vs 10004）。
     */
    boolean canRead(LoginUser user, Long kbId);

    /**
     * 对某个库是否有 <b>MANAGE</b> 权限（改配置、删库、加/撤授权）。
     *
     * <p>只有创建人本人和 {@code perm_level = 'MANAGE'} 的授权能命中。
     * <b>两个刻意的收紧</b>：
     * <ul>
     *   <li><b>{@code INTERNAL} 不算 MANAGE。</b> INTERNAL 的语义是"全公司可读"，
     *       如果它也满足 MANAGE，那每个人都能给这个库加授权、甚至把它删掉。
     *       所以 READ 判定里算 INTERNAL，WRITE/MANAGE 判定里不算。</li>
     *   <li><b>角色 {@code KB_ADMIN} 不自动获得 MANAGE。</b> 文档 §3.3.4 / §3.4.1 写的是
     *       "需该库 MANAGE 权限"，没有"或管理员"这一条。这里不擅自放宽：一旦加了，
     *       管理员就能管理别人的 PRIVATE 库，而这一点在文档里找不到依据。
     *       如果产品确实要"平台管理员可管全部库"，那应该是一个明确的决定
     *       （比如加一个独立的权限位），而不是靠一条隐式的角色旁路。</li>
     * </ul>
     */
    boolean canManage(LoginUser user, Long kbId);

    /**
     * 对某个库是否有 <b>WRITE 及以上</b>权限（往库里传/删文档、重建索引）。
     *
     * <p>命中条件：创建人本人，或存在一条 {@code WRITE} / {@code MANAGE} 的授权。
     *
     * <p><b>{@code INTERNAL} 不算 WRITE。</b> 它的语义是"全公司可读"，如果它也满足 WRITE，
     * 全公司每个人都能往公共库里传文档、删别人的文档、触发全库重建索引 ——
     * 那是写操作。READ 与 WRITE 的分界线就在这里：能看 ≠ 能改。
     *
     * <p>这是三级里最后被真正用到的一级。§3.5.8（删文档）与 §3.5.9（重建索引）要求
     * "需所属库 {@code WRITE} 权限"，而 §3.3 改知识库配置要的是 {@code MANAGE}。
     * 两者的差别是刻意的：**能改库里的内容 ≠ 能改库本身的配置、更 ≠ 能把库删掉**。
     * {@link #effectiveLevels} 之所以返回真实级别而不是压成两档，就是为了这一刻。
     */
    boolean canWrite(LoginUser user, Long kbId);

    /**
     * {@link #canWrite} 的断言版：不满足就抛 {@code 10003}。
     *
     * <p>文案刻意与 {@link #requireManage} 不同（"无权修改该知识库的<b>内容</b>"），
     * 因为这两条会被同一个用户在同一页上撞到：有 WRITE 没 MANAGE 的人点「删文档」能过、
     * 点「删知识库」被拒。文案不说清是哪一档，用户会以为权限系统坏了。
     */
    default void requireWrite(LoginUser user, Long kbId) {
        if (!canWrite(user, kbId)) {
            throw new BizException(ResultCode.FORBIDDEN, "无权修改该知识库的内容：" + kbId);
        }
    }

    /**
     * 批量取"当前用户对这些库分别是哪一级"（{@code MANAGE} / {@code WRITE} / {@code READ}）。
     *
     * <p><b>给列表页用的，用于避免 N+1。</b> {@code GET /api/kb} 的每一行都要带上
     * {@code myPermLevel}，前端据此决定「编辑 / 授权 / 删除」按钮显示不显示。
     * 如果按行去调 {@link #canManage} / {@link #canRead}，一页 10 行至少要 10~20 次查询。
     *
     * <p>返回的 Map 里<b>只包含真的能访问到的库</b>。传进来的 {@code kbIds} 里某个库
     * 谁都无权（比如刚被删了/刚被撤权）时，它不会出现在结果里 —— 调用方必须自己兜底，
     * 不要假设"传进去几个就一定拿回来几个"。
     *
     * <p>判定规则与 {@link #canRead} / {@link #canManage} <b>完全同源</b>，只是把
     * "是否达到某一级"变成了"最高是哪一级"，三者的对照关系：
     *
     * <table border="1">
     *   <caption>同级判定的两种问法</caption>
     *   <tr><th>结果</th><th>{@code canRead}</th><th>{@code canManage}</th></tr>
     *   <tr><td>{@code MANAGE}</td><td>true</td><td>true</td></tr>
     *   <tr><td>{@code WRITE}</td><td>true</td><td><b>false</b></td></tr>
     *   <tr><td>{@code READ}</td><td>true</td><td><b>false</b></td></tr>
     * </table>
     *
     * <p>{@code WRITE} 与 {@code READ} 在 {@code canManage} 上是一样的（都不满足），
     * 但这<b>不代表 WRITE 没有意义</b>：它留给将来的文档上传/编辑
     * （§3.5 的写操作要求该库 WRITE 及以上）。所以这里返回真实级别，而不是
     * 压成"能不能管理"两档 —— 压扁之后再加文档写操作时，就得回来重写这个接口。
     *
     * @param user  登录人；为 {@code null} 时返回空 Map
     * @param kbIds 要查的库；<b>调用方应传当前页的 ID</b>，不要传全量可见库
     * @return kbId → 级别。无权限的库不在 Map 里
     */
    Map<Long, String> effectiveLevels(LoginUser user, Collection<Long> kbIds);

    /**
     * {@link #canRead} 的断言版：不满足就抛 {@code 10003}。
     *
     * <p>做成 default 方法而不是让每个调用方自己写 if + throw —— 错误码与文案
     * 由本接口统一决定，调用方（各模块的 Service）只表达"这里需要读权限"这个意图。
     */
    default void requireRead(LoginUser user, Long kbId) {
        if (!canRead(user, kbId)) {
            throw new BizException(ResultCode.FORBIDDEN, "无权访问该知识库：" + kbId);
        }
    }

    /** {@link #canManage} 的断言版：不满足就抛 {@code 10003} */
    default void requireManage(LoginUser user, Long kbId) {
        if (!canManage(user, kbId)) {
            throw new BizException(ResultCode.FORBIDDEN, "无权管理该知识库：" + kbId);
        }
    }
}
