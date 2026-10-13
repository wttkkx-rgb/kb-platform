package com.itwangkai.kb.modules.kb.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 批量授权请求体（文档 §3.4.1）。
 *
 * <p><b>{@code replace} 的语义</b>：默认 {@code false} = 增量添加，已存在的主体报 20003
 * 但不停下；{@code true} = 先把该库现有授权全部作废，再写入本批。
 *
 * <p>作废走的是<b>逻辑删除</b>（{@code deleted = 1}），不是物理删除 ——
 * "谁在什么时候把某个部门加进来、又因为什么被换掉"是要能追溯的，
 * 这一点和删库时的级联一致（见 {@code KbGrantMapper#logicDeleteByKbId}）。
 * 代价是反复全量覆盖会让 {@code kb_grant} 累积已作废的行，这张表行数不大，可以接受。
 *
 * <p><b>{@code grants} 用 {@code @NotEmpty} 而不是允许空列表</b>：
 * 文档 §3.4.1 把「{@code replace=true} 时 {@code grants} 为空」明确列为失败（10001）。
 * 也就是说<b>没有"清空该库全部授权"这个操作</b> —— 想撤干净只能一条条 DELETE。
 * 这是照着文档来的，不是漏了；如果产品后来要"一键清空"，那应该是一个显式的新接口，
 * 而不是让"传个空数组"这种写法产生破坏性副作用。
 */
@Data
public class AuthorizeReq {

    /**
     * 授权项列表，文档要求 1~200 条。
     *
     * <p>这里必须写 {@code @Valid}，否则 {@link GrantItemReq} 上那些
     * {@code @NotBlank} / {@code @Pattern} <b>一条都不会执行</b> ——
     * 容器元素的校验不会自动级联，这是个很常见的静默失效。
     */
    @NotEmpty(message = "grants 不能为空")
    @Size(max = 200, message = "一次最多授权 200 条")
    @Valid
    private List<GrantItemReq> grants;

    /** 部门授权是否含子部门。{@code null} = 用默认值 {@code true}（文档 §3.4.1） */
    private Boolean includeSubDept;

    /** 是否全量覆盖。{@code null} = 用默认值 {@code false} */
    private Boolean replace;
}
