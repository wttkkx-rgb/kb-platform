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
}
