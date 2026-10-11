package com.itwangkai.kb.modules.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 新建部门入参（文档 §3.2.2）。
 *
 * <p>{@code parentId} 按文档是 <b>string</b>（根节点传 {@code "0"}），不是数字 ——
 * 因为前端所有 ID 都是字符串，混用类型会让 {@code ===} 判断失效。
 * 转成 Long 的动作放在 Service 里，转换失败返回 10001。
 */
@Data
public class DeptCreateReq {

    @NotBlank(message = "部门名称不能为空")
    @Size(max = 32, message = "部门名称不能超过 32 个字符")
    private String name;

    @NotBlank(message = "上级部门不能为空，根部门请传 \"0\"")
    private String parentId;

    /** 同级排序，可选；不传按 0 处理 */
    private Integer sort;
}
