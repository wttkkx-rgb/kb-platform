package com.itwangkai.kb.common.exception;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.trace.TraceId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;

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
    @DisplayName("未实现的接口：404/10004，不能是 500/99999")
    void noResourceFoundIsNotFoundNotServerError() {
        // 从 Spring 6.1 / Boot 3.2 起，没匹配到任何 @RequestMapping 的请求不会直接 404，
        // 而是交给 ResourceHttpRequestHandler 找静态文件，找不到就抛这个异常。
        // 构造器是三个参数（javap 确认），第二个是 resourcePath。
        NoResourceFoundException e = new NoResourceFoundException(
                HttpMethod.GET, "/api/kb", "No static resource api/kb.");

        ResponseEntity<Result<Void>> resp = handler.handleNoResourceFound(e);

        assertThat(resp.getStatusCode().value())
                .as("后端还没实现的接口必须是 404，报成 500 会让前端显示「系统繁忙」、排查方向跑偏")
                .isEqualTo(404);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode())
                .as("必须是 10004，不能落到兜底的 99999")
                .isEqualTo(ResultCode.NOT_FOUND.getCode())
                .isEqualTo(10004);
    }

    @Test
    @DisplayName("请求体不是合法 JSON：400/10001，不能是 500/99999")
    void unreadableBodyIsParamInvalid() {
        // 它**不实现** ErrorResponse（javap 确认：extends HttpMessageConversionException），
        // 所以接不到 handleUnexpected 里那条「带状态码的 4xx」分支，必须显式声明 handler。
        // 这条断言就是在守住这个前提：哪天它改成 implements ErrorResponse 了，本测试要重写。
        HttpMessageNotReadableException e =
                new HttpMessageNotReadableException("JSON parse error", (HttpInputMessage) null);
        assertThat(e)
                .as("前提失效：HttpMessageNotReadableException 变成 ErrorResponse 了")
                .isNotInstanceOf(ErrorResponse.class);

        ResponseEntity<Result<Void>> resp = handler.handleUnreadableBody(e);

        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode()).isEqualTo(10001);
        assertThat(resp.getBody().getMessage())
                .as("不能把 e.getMessage() 透出去，里面带 Java 类型和字段路径")
                .doesNotContain("JSON parse error");
    }

    @Test
    @DisplayName("Spring 自带 4xx（405 等）走兜底也保留自己的 HTTP 状态，不能变 500")
    void springClientErrorsKeepTheirOwnStatus() {
        // 405 没有专门的 handler，只能靠 handleUnexpected 里那条 ErrorResponse 分支接住。
        // 这条测试同时守着「抹平成 400」这个诱人的错误改法：状态码原样带出才不丢信息。
        HttpRequestMethodNotSupportedException e =
                new HttpRequestMethodNotSupportedException("GET", List.of("POST"));

        ResponseEntity<Result<Void>> resp = handler.handleUnexpected(e);

        assertThat(resp.getStatusCode().value())
                .as("405 必须还是 405，抹平成 400 会丢掉「方法用错了」这个信息")
                .isEqualTo(405);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode()).isEqualTo(ResultCode.PARAM_INVALID.getCode());
    }

    @Test
    @DisplayName("真正的 5xx 仍然兜底成 500/99999，新分支不能把服务端故障也当成 4xx")
    void realServerErrorStillFallsThrough() {
        // 反向验证：加了「4xx 保留状态」的分支以后，普通的 NPE 必须原样落兜底。
        // 少了这条，一个写错的 instanceof 就可能把系统故障伪装成 400。
        ResponseEntity<Result<Void>> resp =
                handler.handleUnexpected(new NullPointerException("boom"));

        assertThat(resp.getStatusCode().value()).isEqualTo(500);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getCode()).isEqualTo(99999);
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
