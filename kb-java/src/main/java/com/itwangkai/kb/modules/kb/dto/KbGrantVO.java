package com.itwangkai.kb.modules.kb.dto;

/**
 * 授权列表项（文档 §3.4.2 的 {@code data.list[]}）。
 *
 * <p>{@code grantId} / {@code subjectId} 是 {@code String}，理由同 {@code KbVO}
 * （雪花 ID 超出 JS 安全整数范围，字符串才不会在浏览器里被改掉末几位）。
 *
 * <p>{@code subjectName} 与 {@code grantedByName} <b>允许为 null</b>，
 * 不兜底成空串：主体已被停用/删除、创建人查不到，都是真实存在的状态，
 * 前端应该显示"已失效主体"这类占位符，而不是一片空白。
 * 这也意味着这个字段不能拿来当"是否有名字"的判据 —— 判据是它是否为 null。
 *
 * <p>{@code includeSubDept} 对 {@code subjectType = USER} 的行没有意义（恒为 true），
 * 但仍然照样下发，省得前端按类型分两套字段。
 */
public record KbGrantVO(String grantId,
                        String subjectType,
                        String subjectId,
                        String subjectName,
                        String permLevel,
                        boolean includeSubDept,
                        String grantedByName,
                        String grantedAt) {
}
