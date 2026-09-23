package com.itwangkai.kb.common.exception;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.result.ResultCode;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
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
     * @RequestBody 上的 @Valid 校验失败（JSON 请求体）。
     * <p>把每个字段的错误拼成"字段: 原因"，前端可直接展示。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleMethodArgumentNotValid(MethodArgumentNotValidException e) {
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
