package com.itwangkai.kb.modules.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 新建用户入参（文档 §3.2.4）。
 *
 * <p>约束与文档一致。{@code roles} 不传时由 Service 默认成 {@code ["USER"]}，
 * 不要在这里给默认值 —— 那样"没传"和"传了空数组"就区分不开了，
 * 而语义上这两者应当等价（都表示"用默认角色"）。
 */
@Data
public class UserCreateReq {

    @NotBlank(message = "登录名不能为空")
    @Size(min = 2, max = 32, message = "登录名长度需在 2~32 个字符之间")
    private String username;

    @NotBlank(message = "昵称不能为空")
    @Size(max = 32, message = "昵称不能超过 32 个字符")
    private String nickname;

    @NotBlank(message = "密码不能为空")
    @Size(min = 6, max = 64, message = "密码长度需在 6~64 个字符之间")
    private String password;

    @NotBlank(message = "所属部门不能为空")
    private String deptId;

    /** 角色码列表，可选，默认 {@code ["USER"]} */
    private List<String> roles;
}
