package com.itwangkai.kb.security;

import com.itwangkai.kb.common.result.ResultCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

/**
 * 未认证时的出口：返回统一响应体的 401（业务码 10002）。
 *
 * <p>触发时机：请求需要登录、但 {@link JwtAuthenticationFilter} 没能建立认证
 * （没带 token / token 过期 / token 被拉黑）。
 *
 * <p>提示文案优先取过滤器留下的具体原因（"登录已过期" vs "账号已被禁用"），
 * 让前端能分别处理；取不到就用错误码的默认文案。
 */
@Component
@RequiredArgsConstructor
public class RestAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final SecurityResponseWriter writer;

    @Override
    public void commence(HttpServletRequest request,
                         HttpServletResponse response,
                         AuthenticationException authException) {
        Object reason = request.getAttribute(JwtAuthenticationFilter.AUTH_ERROR_ATTR);
        String message = reason instanceof String s ? s : ResultCode.UNAUTHORIZED.getMessage();
        writer.write(response, ResultCode.UNAUTHORIZED, message);
    }
}
