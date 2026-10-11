package com.itwangkai.kb.modules.user.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 用户列表查询条件（文档 §3.2.3）。
 *
 * <p>分页约束按文档 §1.5：{@code pageNum} 从 1 开始默认 1，{@code pageSize} 默认 10、上限 100。
 *
 * <p><b>上限必须在这里用注解拒绝，不能指望 MyBatis-Plus 的 maxLimit 兜底。</b>
 * 实测（2026-10-09）：{@code PaginationInnerInterceptor.setMaxLimit(500)} 超限时
 * 不抛异常、不打日志，只是把每页条数悄悄改小；前端请求 1000、实际返回 500，
 * 返回体里却仍写着 1000，谁也看不出被截断了。真正的拒绝要在入参上做。
 */
@Data
public class UserQuery {

    /** 登录名 / 昵称模糊匹配 */
    private String keyword;

    /** 部门过滤，<b>含子部门</b>（文档 §3.2.3 明确） */
    private String deptId;

    /** 1 启用 / 0 禁用 */
    private Integer status;

    @Min(value = 1, message = "pageNum 从 1 开始")
    private Integer pageNum = 1;

    @Min(value = 1, message = "pageSize 至少为 1")
    @Max(value = 100, message = "pageSize 不能超过 100")
    private Integer pageSize = 10;
}
