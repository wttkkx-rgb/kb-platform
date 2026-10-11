package com.itwangkai.kb.common.exception;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.trace.TraceId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authorization.AuthorizationDeniedException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 全局异常处理链路的自动化验证。
 *
 * <p>为什么要有这个测试：原先这段逻辑的生产代码里挂着一个 {@code /api/health/boom}
 * 故意抛异常的接口，靠手动 curl 去看返回体 —— 那是把测试桩暴露在真实端口上。
 * 现在把验证搬进测试，那个接口已删除。
 *
 * <p>直接实例化 {@link GlobalExceptionHandler} 调用其 handler 方法，不起 Spring 上下文、
 * 不连数据库：这里要验的是"异常 → 返回体"的映射逻辑，框架的 @RestControllerAdvice
 * 装配属于框架自身行为，不必由这个测试重复背书。
 * （装配本身已于 2026-10-09 在真实运行的实例上验证过：{@code GET /api/health/boom}
 * 返回 HTTP 404 + {@code code=10004}，且响应体与日志里的 traceId 一致。）
 *
 * <p>注意 {@link GlobalExceptionHandler#handleUnexpected} 会打一条 error 日志带完整堆栈
 * —— 测试输出里看到它是预期的，不是测试失败。
 */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    @DisplayName("业务异常：保留自己的错误码与 HTTP 状态，文案原样带出")
    void bizExceptionKeepsItsOwnCodeAndStatus() {
        ResponseEntity<Result<Void>> resp =
                handler.handleBizException(new BizException(ResultCode.NOT_FOUND, "知识库不存在"));

        assertThat(resp.getStatusCode().value())
                .as("HTTP 状态取错误码自带的，不是一律 500")
                .isEqualTo(404);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode()).isEqualTo(10004);
        assertThat(resp.getBody().getMessage()).isEqualTo("知识库不存在");
        assertThat(resp.getBody().getData()).isNull();
    }

    @Test
    @DisplayName("未预期异常：兜底成 99999/500，且不把内部细节泄漏给前端")
    void unexpectedExceptionIsMaskedAsSystemError() {
        String secret = "com.mysql.cj.jdbc.exceptions.SQLException: Table 'kb_platform.user' doesn't exist";

        ResponseEntity<Result<Void>> resp =
                handler.handleUnexpected(new IllegalStateException(secret));

        assertThat(resp.getStatusCode().value()).isEqualTo(500);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode()).isEqualTo(99999);
        assertThat(resp.getBody().getMessage())
                .as("兜底文案必须是固定的，绝不能把 e.getMessage() 透出去")
                .isEqualTo(ResultCode.SYSTEM_ERROR.getMessage())
                .doesNotContain(secret);
    }

    @Test
    @DisplayName("权限不足：@PreAuthorize 抛的 AuthorizationDeniedException 映射成 403/10003，不是 500")
    void accessDeniedIsForbiddenNotServerError() {
        // AuthorizationDeniedException 是 AccessDeniedException 的子类，
        // 这里直接用子类构造，正是 @PreAuthorize 拒绝时抛出的那一个。
        AuthorizationDeniedException denied = new AuthorizationDeniedException("Access Denied");
        assertThat(denied)
                .as("子类关系若变了，说明 Spring Security 换了 API，本测试的前提需要重新确认")
                .isInstanceOf(AccessDeniedException.class);

        ResponseEntity<Result<Void>> resp = handler.handleAccessDenied(denied);

        assertThat(resp.getStatusCode().value())
                .as("已登录但权限不够 —— 必须是 403，不能是 500")
                .isEqualTo(403);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode())
                .as("不能落到兜底的 99999，否则前端只会显示「系统繁忙」")
                .isEqualTo(ResultCode.FORBIDDEN.getCode())
                .isEqualTo(10003);
    }

    @Test
    @DisplayName("traceId 从 MDC 快照进返回体；不在请求线程里时就是 null")
    void traceIdIsSnapshottedFromMdc() {
        // 不在请求线程里 —— TraceIdFilter 没机会写入，返回体里应当是 null
        ResponseEntity<Result<Void>> withoutMdc =
                handler.handleUnexpected(new IllegalStateException("x"));
        assertThat(withoutMdc.getBody()).isNotNull();
        assertThat(withoutMdc.getBody().getTraceId()).isNull();

        MDC.put(TraceId.MDC_KEY, "unit-test-trace-1");
        try {
            ResponseEntity<Result<Void>> withMdc =
                    handler.handleUnexpected(new IllegalStateException("x"));
            assertThat(withMdc.getBody()).isNotNull();
            assertThat(withMdc.getBody().getTraceId())
                    .as("Result 构造时从 MDC 取一次快照，键名必须是 TraceId.MDC_KEY")
                    .isEqualTo("unit-test-trace-1");
        } finally {
            MDC.remove(TraceId.MDC_KEY);
        }
    }
}
