package com.itwangkai.kb.common.result;

import com.itwangkai.kb.common.trace.TraceId;
import lombok.Data;

import java.io.Serializable;

/**
 * 全局统一返回体。所有 {@code /api/**} 接口的响应都是这个结构（含业务失败）。
 *
 * <pre>
 * {
 *   "code": 0,
 *   "message": "success",
 *   "data": {},
 *   "traceId": "7f2a91c4e0b34d18"
 * }
 * </pre>
 *
 * <p>{@code traceId} 由 {@link com.itwangkai.kb.common.trace.TraceIdFilter} 在请求入口写入 MDC，
 * 构造返回体时取一次快照。同一个请求里，日志中的 traceId 与本字段是同一个值，
 * 后续还会通过 {@code X-Trace-Id} 头透传到 Python 侧，跨服务排查问题时靠它串联日志。
 *
 * <p>注意它是<b>快照</b>：如果返回体在异步线程里构造，取不到请求线程的 MDC，会是 {@code null}。
 *
 * @param <T> 业务数据类型
 */
@Data
public class Result<T> implements Serializable {

    private int code;
    private String message;
    private T data;
    private String traceId;

    private Result(int code, String message, T data) {
        this.code = code;
        this.message = message;
        this.data = data;
        this.traceId = TraceId.current();
    }

    /** 成功，无数据 */
    public static Result<Void> ok() {
        return new Result<>(ResultCode.SUCCESS.getCode(), ResultCode.SUCCESS.getMessage(), null);
    }

    /** 成功，带数据 */
    public static <T> Result<T> ok(T data) {
        return new Result<>(ResultCode.SUCCESS.getCode(), ResultCode.SUCCESS.getMessage(), data);
    }

    /** 失败，用错误码自带的文案 */
    public static <T> Result<T> fail(ResultCode resultCode) {
        return new Result<>(resultCode.getCode(), resultCode.getMessage(), null);
    }

    /** 失败，覆盖文案（用于补充上下文，如"参数校验失败：kbId 不能为空"） */
    public static <T> Result<T> fail(ResultCode resultCode, String message) {
        return new Result<>(resultCode.getCode(), message, null);
    }
}
