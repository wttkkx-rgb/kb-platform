package com.itwangkai.kb.modules.user.dto;

import java.util.List;

/**
 * 用户出参。
 *
 * <p>覆盖文档 §3.1.3 的 {@code user} 结构，并带上 §3.2.3 列表额外要求的
 * {@code status}、{@code createdAt}（列表项就是"该结构 + 这两个字段"，
 * 所以直接做一个字段够全的 VO，不必再拆一个只差两个字段的类）。
 *
 * <p><b>ID 全部用 String</b>：文档 §1.6 要求主键在 JSON 里序列化成 string。
 * Long 的 19 位雪花 ID 超过 JS 的 {@code Number.MAX_SAFE_INTEGER}（2^53），
 * 直接返回数字会被前端悄悄改掉末尾几位 —— 症状是"详情能看到、按 ID 跳转却 404"，
 * 而且两个 ID 看起来一模一样。所以转换在 Converter 里显式做，不依赖全局序列化配置。
 *
 * <p><b>没有 password 字段，也不能加。</b>它是 BCrypt 哈希，属于凭据。
 *
 * @param id        用户 ID
 * @param username  登录名
 * @param nickname  昵称
 * @param deptId    所属部门 ID
 * @param deptName  部门名称（已 join 填充，省前端一次请求）
 * @param roles     角色码列表，如 {@code ["USER","KB_ADMIN"]}
 * @param status    1 启用 / 0 禁用
 * @param createdAt 创建时间，ISO-8601 带时区
 */
public record UserVO(String id,
                     String username,
                     String nickname,
                     String deptId,
                     String deptName,
                     List<String> roles,
                     Integer status,
                     String createdAt) {
}
