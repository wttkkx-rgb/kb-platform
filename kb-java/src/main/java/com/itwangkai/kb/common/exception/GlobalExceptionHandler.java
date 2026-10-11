package com.itwangkai.kb.common.exception;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.result.ResultCode;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

/**
 * 全局异常处理器。整个应用唯一的异常出口。
 *
 * <p>设计原则：<b>异常要分类，不能所有异常都返回 500 "系统繁忙"</b>。
 * 参数问题就该是 400，权限问题就该是 403 —— 否则前端无法区分"用户填错了"和"服务挂了"，
 * 用户看到的永远是"系统繁忙"，问题也定位不到。
 *
 * <p>处理顺序：越具体的异常越先匹配（Spring 会选最匹配的 handler）。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 业务异常：可预期的失败。
     * <p>记 warn 不记 error —— 这是正常业务分支，不是系统故障，记 error 会污染告警。
     */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<Result<Void>> handleBizException(BizException e) {
        ResultCode rc = e.getResultCode();
        log.warn("业务异常 code={} message={}", rc.getCode(), e.getMessage());
        return ResponseEntity.status(rc.getHttpStatus())
                .body(Result.fail(rc, e.getMessage()));
    }

    /**
     * 参数校验失败（Bean Validation）。
     *
     * <p>把每个字段的错误拼成"字段: 原因"，前端可直接展示。
     *
     * <p><b>这里接的是 {@link BindException} 而不是只接
     * {@code MethodArgumentNotValidException}</b>，因为入参校验会走到两个不同的异常：
     * <ul>
     *   <li>{@code @RequestBody}（POST/PUT 的 JSON）→ {@code MethodArgumentNotValidException}</li>
     *   <li>查询参数绑定的 POJO（如 GET 列表接口的 {@code ?pageNum=0}）→ {@code BindException}</li>
     * </ul>
     * 从 Spring 6 起 {@code MethodArgumentNotValidException} 是 {@code BindException} 的<b>子类</b>，
     * 所以这一个处理器能把两种情况都接住。只写前者的话，GET 接口的校验失败会掉到最后的
     * 兜底分支，返回 500「系统繁忙」—— 用户明明只是页号填错了，却看起来像服务挂了。
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<Result<Void>> handleBindException(BindException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fieldName(fe) + ": " + fe.getDefaultMessage())
                .collect(Collectors.joining("；"));
        log.warn("参数校验失败 {}", detail);
        return ResponseEntity.status(ResultCode.PARAM_INVALID.getHttpStatus())
                .body(Result.fail(ResultCode.PARAM_INVALID, detail));
    }

    /**
     * 方法参数上的校验失败（@RequestParam / @PathVariable 加约束注解，或 @Validated 在类上）。
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Result<Void>> handleConstraintViolation(ConstraintViolationException e) {
        String detail = e.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .collect(Collectors.joining("；"));
        log.warn("参数校验失败 {}", detail);
        return ResponseEntity.status(ResultCode.PARAM_INVALID.getHttpStatus())
                .body(Result.fail(ResultCode.PARAM_INVALID, detail));
    }

    /**
     * 缺少必填的 query 参数。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Result<Void>> handleMissingParam(MissingServletRequestParameterException e) {
        String detail = "缺少必填参数: " + e.getParameterName();
        log.warn("{}", detail);
        return ResponseEntity.status(ResultCode.PARAM_INVALID.getHttpStatus())
                .body(Result.fail(ResultCode.PARAM_INVALID, detail));
    }

    /**
     * 权限不足（已登录，但角色/权限不够）。
     *
     * <p><b>为什么必须有这个 handler</b>：鉴权被拒有两个不同的发生位置，走两条完全不同的路：
     * <ul>
     *   <li><b>过滤器链上被拒</b>（URL 级规则，如 {@code /internal/**} denyAll）——
     *       发生在 Spring MVC 之前，请求压根进不了 DispatcherServlet，
     *       所以 {@code @RestControllerAdvice} <b>看不到</b>，必须由
     *       {@code security.RestAccessDeniedHandler} 手工写响应。</li>
     *   <li><b>Controller 方法上被拒</b>（{@code @PreAuthorize}）—— 方法已经进了 MVC，
     *       抛出的 {@code AuthorizationDeniedException} 会被 MVC 的异常解析器交给这里。</li>
     * </ul>
     * 少了这一个，{@code @PreAuthorize} 拒绝会掉进兜底分支，变成
     * <b>500「系统繁忙」+ 一整条 ERROR 堆栈</b>。实测（2026-10-11）：普通用户访问
     * {@code GET /api/users} 返回 {@code {"code":99999,"message":"系统繁忙，请稍后重试"}}，
     * 前端只会以为服务挂了；而权限拒绝是正常业务分支，每个被拒请求都打一条 ERROR，
     * 真出故障时也会被淹没。
     *
     * <p>接 {@code AccessDeniedException} 就够了：Spring Security 6+ 的
     * {@code AuthorizationDeniedException}（{@code @PreAuthorize} 抛的就是它）是它的子类。
     *
     * <p>记 warn 并带上用户名，方便排查"谁试图越权"。
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Result<Void>> handleAccessDenied(AccessDeniedException e) {
        LoginUser current = UserContext.get();
        log.warn("权限不足 userId={} username={}",
                current == null ? null : current.id(),
                current == null ? null : current.username());
        return ResponseEntity.status(ResultCode.FORBIDDEN.getHttpStatus())
                .body(Result.fail(ResultCode.FORBIDDEN));
    }

    /**
     * 兜底：未预期的异常。
     * <p>这里才记 error 并打完整堆栈 —— 只有走到这儿才是真正的系统故障。
     * <p><b>不要把 e.getMessage() 返回给前端</b>：可能包含 SQL、文件路径等内部信息。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnexpected(Exception e) {
        log.error("未预期的系统异常", e);
        return ResponseEntity.status(ResultCode.SYSTEM_ERROR.getHttpStatus())
                .body(Result.fail(ResultCode.SYSTEM_ERROR));
    }

    /** 优先用 field 名，匿名参数时退回对象名 */
    private static String fieldName(FieldError fe) {
        return fe.getField() == null || fe.getField().isBlank() ? fe.getObjectName() : fe.getField();
    }
}
