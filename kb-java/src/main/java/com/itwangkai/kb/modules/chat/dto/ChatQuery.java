package com.itwangkai.kb.modules.chat.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 会话列表查询条件（文档 §3.6.2）。
 *
 * <p>分页约束按文档 §1.5，与 {@code KbQuery} / {@code DocQuery} 同一套数值
 * （默认 10、上限 100）。上限必须在注解里拒绝 —— MyBatis-Plus 的 {@code maxLimit}
 * 是静默截断，既不改返回体里的 {@code pageSize} 也不报错，不能当校验用。
 *
 * <p><b>没有"按关键字搜会话"参数</b>：§3.6.2 的 Query 只列了 {@code pageNum} /
 * {@code pageSize}，不凭猜测加。
 */
@Data
public class ChatQuery {

    @Min(value = 1, message = "pageNum 从 1 开始")
    private Integer pageNum = 1;

    @Min(value = 1, message = "pageSize 至少为 1")
    @Max(value = 100, message = "pageSize 不能超过 100")
    private Integer pageSize = 10;
}
