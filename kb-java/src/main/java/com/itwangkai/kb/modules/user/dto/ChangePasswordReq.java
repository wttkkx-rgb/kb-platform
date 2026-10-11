package com.itwangkai.kb.modules.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 自助改密入参（{@code PUT /api/auth/password}）。
 *
 * <p><b>接口文档里没有这个接口</b> —— 文档 §3.1 只有登录/退出/当前用户三个，
 * 所以这是按你需要新增的设计，不要以为漏看了哪一节。
 *
 * <p><b>为什么原密码只校验非空、不校验最短长度</b>：最短长度是"新密码"的规则。
 * 老密码是历史既成事实，如果它也要求 ≥6 位，哪天出现一个更早建出来的短密码账号，
 * 那个人就永远改不了密码了 —— 校验规则只应该约束"将来要写入的值"。
 */
@Data
public class ChangePasswordReq {

    @NotBlank(message = "原密码不能为空")
    @Size(max = 64, message = "原密码长度不能超过 64 个字符")
    private String oldPassword;

    @NotBlank(message = "新密码不能为空")
    @Size(min = 6, max = 64, message = "新密码长度需在 6~64 个字符之间")
    private String newPassword;
}
