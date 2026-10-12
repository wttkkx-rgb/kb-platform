package com.itwangkai.kb.modules.kb.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 知识库列表查询条件（文档 §3.3.2）。
 *
 * <p>分页约束按文档 §1.5，与 {@code UserQuery} 同一套数值（默认 10、上限 100）。
 * 上限必须在注解里拒绝 —— 不能指望 MyBatis-Plus 的 {@code maxLimit} 兜底，
 * 它是静默截断、不报错也不改返回体里的 {@code pageSize}。
 *
 * <p><b>没有"按创建人过滤"参数</b>：文档 §3.3.2 没设计这个字段，不凭猜测加。
 * 列表本身就是"当前用户有权访问的库"，那个视角已经够用。
 */
@Data
public class KbQuery {

    /** 名称 / 描述模糊匹配 */
    private String keyword;

    @Pattern(regexp = "^$|^(PRIVATE|INTERNAL)$", message = "visibility 只能是 PRIVATE 或 INTERNAL")
    private String visibility;

    @Min(value = 1, message = "pageNum 从 1 开始")
    private Integer pageNum = 1;

    @Min(value = 1, message = "pageSize 至少为 1")
    @Max(value = 100, message = "pageSize 不能超过 100")
    private Integer pageSize = 10;
}
