package com.itwangkai.kb.security;

import com.itwangkai.kb.common.result.ResultCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

/**
 * 已认证但权限不足时的出口：返回统一响应体的 403（业务码 10003）。
 *
 * <p>与 401 的区别要守住：<b>401 = 你是谁不知道，去登录；403 = 知道你是谁，但你不能干这个</b>。
 * 例如普通用户调 {@code POST /api/depts}（需要 KB_ADMIN）应当拿到 403，而不是 401 ——
 * 否则前端会把他踢去登录页，而他明明是登录状态，来回跳转，体验很怪。
 */
@Component
@RequiredArgsConstructor
public class RestAccessDeniedHandler implements AccessDeniedHandler {

    private final SecurityResponseWriter writer;

    @Override
    public void handle(HttpServletRequest request,
                       HttpServletResponse response,
                       AccessDeniedException accessDeniedException) {
        writer.write(response, ResultCode.FORBIDDEN);
    }
}
