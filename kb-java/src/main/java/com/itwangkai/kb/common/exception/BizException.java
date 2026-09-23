package com.itwangkai.kb.common.exception;

import com.itwangkai.kb.common.result.ResultCode;
import lombok.Getter;

/**
 * 业务异常。业务代码里所有"可预期的失败"都抛它，由 {@link GlobalExceptionHandler} 统一转成响应。
 *
 * <p>约定：<b>不要在业务代码里返回 null 表示失败，也不要用一堆 if-else 拼错误字符串</b>。
 * 失败就用枚举，前端和日志里都能精确分类。
 *
 * <p>典型用法：
 * <pre>
 * if (kb == null) {
 *     throw new BizException(ResultCode.NOT_FOUND, "知识库不存在: " + kbId);
 * }
 * </pre>
 *
 * <p>继承 RuntimeException 而非受检异常：业务失败不需要强制调用方处理，
 * 否则每一层都要写 try-catch 或 throws，代码会被噪声淹没。
 */
@Getter
public class BizException extends RuntimeException {

    private final ResultCode resultCode;

    public BizException(ResultCode resultCode) {
        super(resultCode.getMessage());
        this.resultCode = resultCode;
    }

    /** 覆盖默认文案，用于补充具体上下文（哪个 ID、哪个字段） */
    public BizException(ResultCode resultCode, String message) {
        super(message);
        this.resultCode = resultCode;
    }

    public BizException(ResultCode resultCode, String message, Throwable cause) {
        super(message, cause);
        this.resultCode = resultCode;
    }
}
