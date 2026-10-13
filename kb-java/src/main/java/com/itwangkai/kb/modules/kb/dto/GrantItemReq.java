package com.itwangkai.kb.modules.kb.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 批量授权里的<b>单条</b>授权项（文档 §3.4.1 的 {@code grants[]}）。
 *
 * <p>{@code subjectId} 是 {@code String} 而不是 {@code Long}：文档 §1.6 要求所有 ID
 * 在 JSON 里是字符串（雪花 ID 超出 JS 安全整数范围），前端发回来的也一定是字符串。
 * 转 {@code Long} 在 Service 里用 {@code IdUtils.parseLong} 做，<b>单条失败只影响这一条</b>
 * （记进 {@code failedItems}），不阻断整批。
 *
 * <p>三个字段都用 {@code @Pattern} 而不是自定义枚举校验：值域就是文档写死的那几个字面量，
 * 用注解能顺带把合法值写进报错文案里，前端拿到就能直接提示。
 * 注意 {@code @Pattern} 是<b>整体匹配</b>（{@code matches()}），不需要写 {@code ^$} 兜空
 * —— 空串在这里是非法值，应该报错；而查询条件里的空串是"不过滤"，那才需要放行。
 */
@Data
public class GrantItemReq {

    /** {@code DEPT} / {@code USER} */
    @NotBlank(message = "subjectType 不能为空")
    @Pattern(regexp = "DEPT|USER", message = "subjectType 只能是 DEPT 或 USER")
    private String subjectType;

    /** 部门 ID 或用户 ID，字符串形式 */
    @NotBlank(message = "subjectId 不能为空")
    private String subjectId;

    /** {@code READ} / {@code WRITE} / {@code MANAGE} */
    @NotBlank(message = "permLevel 不能为空")
    @Pattern(regexp = "READ|WRITE|MANAGE", message = "permLevel 只能是 READ / WRITE / MANAGE")
    private String permLevel;
}
