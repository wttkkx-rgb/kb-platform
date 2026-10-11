package com.itwangkai.kb.security;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.result.ResultCode;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 安全层的统一响应输出。
 *
 * <p><b>为什么需要它</b>：安全层的拒绝发生在 Spring MVC <b>之前</b>，
 * {@code @RestControllerAdvice} 根本接不到（{@code GlobalExceptionHandler} 处理的是
 * DispatcherServlet 之后的异常）。如果不在这里自己写响应，401/403 就会返回
 * Tomcat 默认的 HTML 错误页 —— 前端拿到的不是统一结构，解析直接失败。
 *
 * <p>所以这里手工输出与 {@code Result} 完全一致的结构，保持"所有 /api/** 响应同构"的约定。
 *
 * <p>用 {@code tools.jackson.databind.ObjectMapper}（Jackson 3，Boot 4 的默认 JSON 库）。
 * 注意 Jackson 3 的包名从 {@code com.fasterxml.jackson} 改成了 {@code tools.jackson}，
 * 照抄 Boot 3 的代码会编译不过。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SecurityResponseWriter {

    private final ObjectMapper objectMapper;

    public void write(HttpServletResponse response, ResultCode code) {
        write(response, code, code.getMessage());
    }

    /**
     * @param code   错误码（决定 HTTP 状态码，见 ResultCode 里的 httpStatus）
     * @param message 可展示的中文提示；覆盖错误码自带的文案
     */
    public void write(HttpServletResponse response, ResultCode code, String message) {
        response.setStatus(code.getHttpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        try {
            // traceId 会由 Result 的构造函数从 MDC 里取快照（TraceIdFilter 排在 Security 链之前，取得到）
            response.getWriter().write(objectMapper.writeValueAsString(Result.fail(code, message)));
        } catch (IOException e) {
            // 客户端提前断开是常态（比如用户刷新页面），不该刷 error 日志
            log.warn("写安全层响应失败：{}", e.getMessage());
        }
    }
}
