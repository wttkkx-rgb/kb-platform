package com.itwangkai.kb.modules.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 管理员重置他人密码入参（{@code PUT /api/users/{id}/password}）。
 *
 * <p>同样<b>不在接口文档里</b>，属于新增设计（见 {@link ChangePasswordReq} 的说明）。
 *
 * <p><b>这里刻意没有原密码字段</b>：管理员本来就不该知道别人的密码（库里存的是 BCrypt
 * 哈希，管理员也拿不到明文）。这个接口的定位是"有人忘了密码、本人又登不进系统"，
 * 靠的是"操作者本人有 KB_ADMIN 权限"这件事，而不是"他知道原密码"。
 *
 * <p>也正因为不需要原密码，这个接口<b>不允许改自己</b> ——
 * 否则一个偷到管理员 token 的人可以直接把管理员密码改掉，把账号永久夺走；
 * 改自己必须走 {@code PUT /api/auth/password} 并提供原密码。
 */
@Data
public class ResetPasswordReq {

    @NotBlank(message = "新密码不能为空")
    @Size(min = 6, max = 64, message = "新密码长度需在 6~64 个字符之间")
    private String newPassword;
}
