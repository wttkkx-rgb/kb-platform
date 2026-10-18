package com.itwangkai.kb.common.exception;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.result.ResultCode;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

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
     * 路径压根没有对应的接口（后端还没实现，或者前端把 URL 拼错了）。
     *
     * <p><b>为什么必须有它</b>：从 Spring 6.1 / Boot 3.2 起，没匹配到任何 {@code @RequestMapping}
     * 的请求不会直接 404，而是交给静态资源处理器去找文件，找不到就抛这个异常。
     * 一旦被下面的兜底分支接住，就变成 <b>500 + 99999「系统繁忙」</b>。
     *
     * <p>实测（2026-10-11，用户在「知识库」页面看到的红色报错）：未实现的
     * {@code /api/kb}、{@code /api/doc}、{@code /api/chat} 全部返回 500，
     * 前端于是把"后端还没做"显示成"服务挂了"，排查方向当场跑偏 ——
     * 这正是 {@code ResultCode.NOT_FOUND} 存在的意义。
     *
     * <p>记 warn 不记 error：这不是系统故障，是"这条路由还没有"。
     * 请求路径只记日志、不进响应体（可能带用户输入）。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Result<Void>> handleNoResourceFound(NoResourceFoundException e) {
        log.warn("接口不存在：{} {}", e.getHttpMethod(), e.getResourcePath());
        return ResponseEntity.status(ResultCode.NOT_FOUND.getHttpStatus())
                .body(Result.fail(ResultCode.NOT_FOUND, "接口不存在或尚未实现"));
    }

    /**
     * 请求体读不出来：不是合法 JSON、字段类型对不上、编码不对等。
     *
     * <p><b>为什么要单独接</b>：它是调用方把请求写错了（400），
     * 却被兜底分支报成 500「系统繁忙」，调用方会去查服务端日志，白费功夫。
     *
     * <p>注意它**不实现** {@code ErrorResponse}（用 javap 确认过：
     * {@code extends HttpMessageConversionException}，没有 implements），
     * 所以下面那条"带状态码的 4xx"通用分支接不到它，必须显式声明。
     *
     * <p>不把 {@code e.getMessage()} 返回给前端：里面带完整的 Java 类型与字段路径。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Result<Void>> handleUnreadableBody(HttpMessageNotReadableException e) {
        log.warn("请求体无法解析：{}", e.getClass().getSimpleName());
        return ResponseEntity.status(ResultCode.PARAM_INVALID.getHttpStatus())
                .body(Result.fail(ResultCode.PARAM_INVALID, "请求体格式错误，应为合法 JSON"));
    }

    /**
     * multipart 上传超限（容器层闸门）。
     *
     * <p><b>不接这个异常的后果（很容易漏）</b>：{@code MaxUploadSizeExceededException} 是
     * 容器在**进入 Controller 之前**抛的，它跟业务代码一点关系都没有。不单独接的话会掉进
     * 下面的兜底分支 —— 用户传了一个 60MB 的 PDF，看到的是「系统繁忙，请稍后重试」，
     * 于是他会以为服务挂了、反复重试，而真正的原因只是"文件超过 50MB"。
     * 映射成 {@code 30002} 之后，前端能直接说清"文件太大"。
     *
     * <p>用 {@code DOC_TOO_LARGE} 而不是 {@code PARAM_INVALID}：这是文档域自己的语义，
     * 与业务层那道闸门（{@code LocalDiskStorage#save}）用同一个码 ——
     * 用户无论撞到哪一层，看到的提示必须一样，否则"我传 60MB 说文件太大、
     * 传 51MB 说系统繁忙"这种事会把人绕晕。
     *
     * <p>文案里刻意带上限值：{@code 30002} 的默认文案是"文件超过大小限制"，
     * 但没说上限是多少，用户只能靠猜。
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleMaxUploadSize(MaxUploadSizeExceededException e) {
        long maxBytes = e.getMaxUploadSize();
        String limit = maxBytes > 0 ? (maxBytes / 1024 / 1024) + " MB" : "配置的上限";
        // 记 warn 不记 error：这是用户输入导致的正常拒绝，不是系统故障
        log.warn("上传文件超过容器限制 maxUploadSize={} bytes", maxBytes);
        return ResponseEntity.status(ResultCode.DOC_TOO_LARGE.getHttpStatus())
                .body(Result.fail(ResultCode.DOC_TOO_LARGE, "文件超过大小限制（上限 " + limit + "）"));
    }

    /**
     * 兜底：未预期的异常。
     * <p>这里才记 error 并打完整堆栈 —— 只有走到这儿才是真正的系统故障。
     * <p><b>不要把 e.getMessage() 返回给前端</b>：可能包含 SQL、文件路径等内部信息。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnexpected(Exception e) {
        // Spring 自己带状态码的异常（405 方法不支持、415 Content-Type 不支持、
        // 以及上面没单独接的其它 4xx）属于"请求用错了"，不是系统故障。
        // 实测（2026-10-11）：这些以前**全都被兜底成 500 + 99999**。
        if (e instanceof ErrorResponse errorResponse
                && errorResponse.getStatusCode().is4xxClientError()) {
            int httpStatus = errorResponse.getStatusCode().value();
            ResultCode code = switch (httpStatus) {
                case 403 -> ResultCode.FORBIDDEN;
                case 404 -> ResultCode.NOT_FOUND;
                // 400 / 405 / 415 等统一归"请求不合法"。业务码取 10001 那句，
                // 但 HTTP 状态**保留原始值**（405 仍是 405）—— 抹平成 400 反而丢信息。
                default -> ResultCode.PARAM_INVALID;
            };
            log.warn("请求不合法 status={} type={}", httpStatus, e.getClass().getSimpleName());
            return ResponseEntity.status(httpStatus).body(Result.fail(code));
        }

        log.error("未预期的系统异常", e);
        return ResponseEntity.status(ResultCode.SYSTEM_ERROR.getHttpStatus())
                .body(Result.fail(ResultCode.SYSTEM_ERROR));
    }

    /**
     * 把一个异常渲染成响应体（分发到上面那些具体的处理器）。
     *
     * <p><b>为什么需要这么一个"自己调自己"的入口</b>：{@code @ExceptionHandler} 走的是
     * Spring 的内容协商 —— 它会**按客户端的 {@code Accept} 头挑消息转换器**。这对绝大多数
     * 接口没问题，但对 {@code /api/ai/chat} 是致命的：那个接口的客户端会带
     * {@code Accept: text/event-stream}（§3.6.5 的原文就是这么写的），于是 Spring
     * 找不到能把 {@code Result} 写成事件流的转换器，抛
     * {@code HttpMediaTypeNotAcceptableException}，最后退化成容器的错误页 ——
     * **响应体里连 {@code code} 都没有**。
     *
     * <p>真机实测（2026-10-16）：{@code 403 / 10003} 与 {@code 404 / 10004} 都变成了
     * <b>500 + 默认错误页</b>，日志里却是"业务异常 code=10004"已经打出来了 ——
     * 也就是说映射是对的，**只是没人能把它写出去**。
     *
     * <p>所以那个接口自己写响应（见 {@code AiProxyController} 的局部异常处理器），
     * 而这里只提供"异常 → 状态码 + 响应体"的映射，**保证两边用的是同一份码表与文案**。
     * 不要在这里加第二个 {@code @ExceptionHandler}，也不要让调用方自己判 {@code instanceof}。
     */
    public ResponseEntity<Result<Void>> render(Exception e) {
        if (e instanceof BizException biz) {
            return handleBizException(biz);
        }
        if (e instanceof BindException bind) {
            return handleBindException(bind);
        }
        if (e instanceof ConstraintViolationException violation) {
            return handleConstraintViolation(violation);
        }
        if (e instanceof MissingServletRequestParameterException missing) {
            return handleMissingParam(missing);
        }
        if (e instanceof AccessDeniedException denied) {
            return handleAccessDenied(denied);
        }
        if (e instanceof NoResourceFoundException notFound) {
            return handleNoResourceFound(notFound);
        }
        if (e instanceof HttpMessageNotReadableException unreadable) {
            return handleUnreadableBody(unreadable);
        }
        if (e instanceof MaxUploadSizeExceededException tooLarge) {
            return handleMaxUploadSize(tooLarge);
        }
        return handleUnexpected(e);
    }

    /** 优先用 field 名，匿名参数时退回对象名 */
    private static String fieldName(FieldError fe) {
        return fe.getField() == null || fe.getField().isBlank() ? fe.getObjectName() : fe.getField();
    }
}
