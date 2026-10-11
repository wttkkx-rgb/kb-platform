package com.itwangkai.kb.common.context;

import java.io.Serializable;
import java.util.List;

/**
 * 当前登录人（认证主体）。JWT 解析后的产物，同时也是 Spring Security 里的 principal。
 *
 * <p><b>为什么放在 {@code common/context} 而不是文档 §5.1 写的 {@code security/}</b>：
 * {@link UserContext} 按文档在 {@code common/context/}，而 {@code common} 是最底层、不允许
 * 依赖任何上层包（文档 §5.3 规则 R1/R3）。若把 LoginUser 放在 {@code security/}，
 * 就变成 {@code common} ↔ {@code security} 的包循环。语义不变，位置挪一下消除循环。
 *
 * <p>用 {@code record}：登录人一旦确定就不该被改写。以前见过把 principal 当可变对象用，
 * 中途改了 {@code deptId} 导致同一个请求里权限判定两次结果不同，很难查。
 *
 * @param id       用户 ID（sys_user.id）
 * @param username 登录名
 * @param nickname 昵称
 * @param deptId   所属部门 ID —— <b>权限过滤的唯一输入</b>，不能是快照之外的推断值
 * @param roles    角色码，如 {@code ["USER","KB_ADMIN"]}
 */
public record LoginUser(Long id,
                        String username,
                        String nickname,
                        Long deptId,
                        List<String> roles) implements Serializable {

    /** 管理端角色码：新建/编辑部门、用户，以及知识库的 MANAGE 操作都看它 */
    public static final String ROLE_ADMIN = "KB_ADMIN";

    /** 普通用户角色码 */
    public static final String ROLE_USER = "USER";

    public LoginUser {
        roles = roles == null ? List.of() : List.copyOf(roles);
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    public boolean isAdmin() {
        return hasRole(ROLE_ADMIN);
    }
}
