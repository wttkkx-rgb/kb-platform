package com.itwangkai.kb.modules.perm.service.impl;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.modules.perm.mapper.KbPermissionMapper;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import com.itwangkai.kb.modules.user.service.DeptService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 可见性判定实现。
 *
 * <p>用两次查询而不是一条大 SQL：先去 {@link DeptService} 拿到用户部门的祖先链
 * （部门表很小、已在内存里建好索引），再把链交给 {@link KbPermissionMapper} 做一次
 * {@code EXISTS} 判定。这样"含子部门"的语义（严格祖先 + {@code include_sub_dept=1}）
 * 留在了 Java 侧的注释里，比埋在一条多条件 SQL 里好维护 ——
 * 那段规则实际上很容易理解错（见 XML 里的说明）。
 *
 * <p>注意这里<b>没有缓存</b>。文档 §3.4.3 明确「删除授权后检索层立即失效（无缓存脏读，
 * 检索时实时取授权集）」。加缓存就得处理失效，而授权变更本来就是低频操作，
 * 现阶段不值得为它引入一致性风险。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbPermissionServiceImpl implements KbPermissionService {

    /**
     * 「READ 及以上」包含的级别。级别之间的包含关系在这里显式写出来，
     * 而不是在 SQL 里比字符串大小 —— 后者靠的是 'M' &gt; 'R' 这种字母顺序碰巧成立，
     * 换一个枚举值就崩，而且崩的方式是"权限悄悄变宽/变窄"，不报错。
     *
     * <p>这里用字面量而不是引用 {@code KbGrant} 的常量：perm 是比 kb 更底层的判定层，
     * 让它去 import kb 的实体类方向不对（kb 的 service 本来就依赖 perm 的 service，
     * 反过来的依赖会让"权限判定独立于业务模块"这件事变模糊）。
     * 代价是枚举值改名时这里不会跟着改 —— 由测试兜住。
     */
    private static final List<String> LEVELS_AT_LEAST_READ = List.of("READ", "WRITE", "MANAGE");

    /** 「MANAGE」：只有这一个级别算 */
    private static final List<String> LEVELS_MANAGE = List.of("MANAGE");

    private final KbPermissionMapper permissionMapper;
    private final DeptService deptService;

    @Override
    public List<Long> accessibleKbIds(LoginUser user) {
        if (user == null || user.id() == null) {
            return List.of();
        }
        // 部门为空的用户仍然可能通过"用户级授权""自己建的库""INTERNAL 库"拿到可见范围，
        // 所以这里不能因为 deptId 为空就直接返回空列表。
        List<Long> ancestorDeptIds = user.deptId() == null
                ? List.of()
                : deptService.ancestorIdsOf(user.deptId());

        List<Long> kbIds = permissionMapper.selectAccessibleKbIds(user.id(), user.deptId(), ancestorDeptIds);
        log.debug("可见库判定 userId={} deptId={} ancestorDepts={} -> {} 个库",
                user.id(), user.deptId(), ancestorDeptIds, kbIds.size());
        return kbIds;
    }

    @Override
    public boolean canRead(LoginUser user, Long kbId) {
        // INTERNAL 算 READ：这是它的定义（全公司可读）
        return hasPermission(user, kbId, LEVELS_AT_LEAST_READ, true);
    }

    @Override
    public boolean canManage(LoginUser user, Long kbId) {
        // INTERNAL **不算** MANAGE，见接口注释
        return hasPermission(user, kbId, LEVELS_MANAGE, false);
    }

    /**
     * 两个判定共用的取参 + 调用。抽出来是为了让"回环来源校验""部门祖先怎么算"
     * 这类容易写歪的步骤只有一处。
     */
    private boolean hasPermission(LoginUser user, Long kbId, List<String> levels, boolean includeInternal) {
        if (user == null || user.id() == null || kbId == null) {
            return false;
        }
        List<Long> ancestorDeptIds = user.deptId() == null
                ? List.of()
                : deptService.ancestorIdsOf(user.deptId());

        boolean allowed = permissionMapper.hasPermission(
                kbId, user.id(), user.deptId(), ancestorDeptIds, levels, includeInternal);
        log.debug("权限判定 userId={} kbId={} 需要={} 含INTERNAL={} -> {}",
                user.id(), kbId, levels, includeInternal, allowed);
        return allowed;
    }
}
