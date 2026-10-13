package com.itwangkai.kb.modules.kb.dto;

/**
 * 批量授权里<b>失败的那一条</b>（文档 §3.4.1 的 {@code failedItems[]}）。
 *
 * <p>{@code code} 是业务码而不是 HTTP 状态：这一批整体是 200，
 * 只有逐条看 {@code code} 才知道哪条没成。文档给的三种：
 * <ul>
 *   <li>{@code 20003} 该主体已授权（重复）</li>
 *   <li>{@code 20004} 授权主体不存在</li>
 *   <li>{@code 10001} 参数不合法（{@code subjectId} 不是数字 ID 这种）</li>
 * </ul>
 *
 * <p>{@code subjectId} 回显的是<b>请求里的原值</b>（字符串），不是解析后的数字 ——
 * 解析都可能失败，回显原值前端才能对着自己发出去的那一条定位。
 */
public record GrantFailedItem(String subjectId, int code, String message) {
}
