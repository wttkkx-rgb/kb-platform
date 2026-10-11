package com.itwangkai.kb.modules.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 登录入参（文档 §3.1.1）。
 *
 * <p>约束与文档一致：{@code username} 2~32 字符，{@code password} 6~64 字符。
 * 这两条在文档里对应失败码 {@code 10001 用户名或密码为空}，所以用 Bean Validation
 * 直接拦在 Controller 入口，不要等到 Service 里再判 —— 参数问题就该返回 400（10001），
 * 而不是 401（10002），前端据此能区分"我少填了"和"我密码错了"。
 */
@Data
public class LoginReq {

    @NotBlank(message = "登录名不能为空")
    @Size(min = 2, max = 32, message = "登录名长度需在 2~32 个字符之间")
    private String username;

    @NotBlank(message = "密码不能为空")
    @Size(min = 6, max = 64, message = "密码长度需在 6~64 个字符之间")
    private String password;
}
