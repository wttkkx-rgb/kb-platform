package com.itwangkai.kb.modules.perm.service;

import com.itwangkai.kb.common.context.LoginUser;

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
}
