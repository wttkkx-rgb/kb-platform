package com.itwangkai.kb.modules.perm.service;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;

import java.util.List;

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
