package com.itwangkai.kb.modules.kb.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 授权列表查询条件（文档 §3.4.2）。
 *
 * <p>{@code subjectType} 的 {@code @Pattern} 里<b>带了空串分支</b>
 * （{@code ^$|^(DEPT|USER)$}）：查询参数和请求体不一样，
 * 前端"下拉框没选"时常见做法就是发一个空串过来，语义是"不过滤"。
 * 不放行空串的话，用户什么都没选反而收到一个格式错误，很莫名其妙。
 * 这一点和 {@code GrantItemReq} 里的 {@code subjectType} 相反 —— 那里空串确实非法。
 */
@Data
public class KbGrantQuery {

    /** {@code DEPT} / {@code USER}；空串表示不过滤 */
    @Pattern(regexp = "^$|^(DEPT|USER)$", message = "subjectType 只能是 DEPT 或 USER")
    private String subjectType;

    @Min(value = 1, message = "pageNum 从 1 开始")
    private Integer pageNum = 1;

    @Min(value = 1, message = "pageSize 至少为 1")
    @Max(value = 100, message = "pageSize 不能超过 100")
    private Integer pageSize = 20;
}
