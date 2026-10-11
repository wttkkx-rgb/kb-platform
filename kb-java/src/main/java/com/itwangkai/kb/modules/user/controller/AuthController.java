package com.itwangkai.kb.modules.user.controller;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.modules.user.dto.ChangePasswordReq;
import com.itwangkai.kb.modules.user.dto.LoginReq;
import com.itwangkai.kb.modules.user.dto.LoginVO;
import com.itwangkai.kb.modules.user.dto.MeVO;
import com.itwangkai.kb.modules.user.service.AuthService;
import com.itwangkai.kb.security.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证接口（文档 §3.1）。
 *
 * <p>Controller 只做三件事：**接收参数、做 Bean Validation、把结果包成 {@code Result}**。
 * 业务规则一律在 Service（文档 §5.2：controller 禁止写业务规则、禁止直连 Mapper）。
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private static final String BEARER_PREFIX = "Bearer ";

    private final AuthService authService;

    /**
     * 登录。唯一放行的 /api 接口，见 SecurityConfig 的白名单。
     *
     * <p>这里多接一个 {@link HttpServletRequest} 只为取客户端 IP（限流的 IP 维度）。
     * 解析逻辑在 {@link ClientIp#resolve}，原因是 nginx 反代后
     * {@code getRemoteAddr()} 恒为 127.0.0.1，直接拿它当维度会"一人爆破、全员被锁"。
     */
    @PostMapping("/login")
    public Result<LoginVO> login(@Valid @RequestBody LoginReq req, HttpServletRequest request) {
        return Result.ok(authService.login(req, ClientIp.resolve(request)));
    }

    /**
     * 退出登录。
     *
     * <p>要带 token —— 因为要把"这个 token"拉黑（按 jti），
     * 光知道"有个用户退出了"没法定位到具体是哪一个 token。
     *
     * <p><b>这个接口在 SecurityConfig 里是 permitAll，不要改回 authenticated()。</b>
     * 否则 token 已过期/已作废时，请求会被过滤器先拦成 401，到不了这里，
     * "退出登录永远成功"的承诺就破了。下面 {@code resolveToken} 返回 null 也不报错，
     * 正是为此 —— 没 token / token 坏了，什么都不做，直接返回成功。
     */
    @PostMapping("/logout")
    public Result<Void> logout(HttpServletRequest request) {
        authService.logout(resolveToken(request));
        return Result.ok();
    }

    /** 当前用户信息 + 可访问知识库，前端首屏用 */
    @GetMapping("/me")
    public Result<MeVO> me() {
        return Result.ok(authService.me());
    }

    /**
     * 自助改密（新增接口，文档 §3.1 里没有）。
     *
     * <p>需要登录，且必须提供原密码。返回 200 之后<b>本次请求用的 token 也已失效</b>，
     * 调用方应当清掉本地 token 并跳登录页 —— 前端要按这个语义做提示，
     * 否则用户改完密码点下一个按钮会莫名被踢出去。
     */
    @PutMapping("/password")
    public Result<Void> changePassword(@Valid @RequestBody ChangePasswordReq req) {
        authService.changePassword(req);
        return Result.ok();
    }

    private static String resolveToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return null;
        }
        return header.substring(BEARER_PREFIX.length()).trim();
    }
}
