package com.itwangkai.kb.modules.user.dto;

import java.util.List;

/**
 * 当前用户信息（文档 §3.1.3）。
 *
 * <p>这是"前端首屏需要的一次性聚合查询"：除了身份，还带上
 * {@code accessibleKbIds} —— 前端据此决定菜单显示什么、空态怎么写，
 * 不用再单独调一次知识库列表。
 *
 * <p>注意 {@code accessibleKbIds} 是<b>结果</b>而不是权限规则本身。
 * 判定逻辑在 {@code KbPermissionService}（唯一的权限入口），
 * 不要在前端或其它模块里重新拼一套判断。
 *
 * @param id               用户 ID
 * @param username         登录名
 * @param nickname         昵称
 * @param deptId           所属部门 ID —— 权限过滤的唯一输入
 * @param deptName         部门名称
 * @param roles            角色码列表
 * @param accessibleKbIds  可访问的知识库 ID 集合（部门授权 ∪ 用户授权 ∪ INTERNAL ∪ 自己建的）
 */
public record MeVO(String id,
                   String username,
                   String nickname,
                   String deptId,
                   String deptName,
                   List<String> roles,
                   List<String> accessibleKbIds) {
}
