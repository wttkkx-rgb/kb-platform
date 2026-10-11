package com.itwangkai.kb.common.context;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;

/**
 * 当前登录人的线程级上下文。
 *
 * <p>由 {@code security/JwtAuthenticationFilter} 在请求进入时写入、请求结束时清理。
 * 业务代码只调 {@link #get()} / {@link #require()} / {@link #currentUserId()} 取值，
 * <b>不要</b>自己 set，也不要把它当参数一层层往下传 —— 几乎每个 Service 都要用，
 * 传参会污染所有方法签名。
 *
 * <p>与 traceId 同理：Tomcat 的工作线程是<b>复用</b>的，不清理就会串号 ——
 * 下一个请求会读到上一个请求的登录人，这是会造成越权的严重问题，不是"日志难看"。
 * 清理放在 {@code JwtAuthenticationFilter} 的 {@code finally} 里，与 traceId 的处理方式一致。
 *
 * <p>它是<b>线程级</b>的：异步线程里取不到（与 {@code TraceId} 相同的限制）。
 * 真要在异步里用，必须手工传递。
 */
public final class UserContext {

    private static final ThreadLocal<LoginUser> HOLDER = new ThreadLocal<>();

    private UserContext() {
    }

    /** 写入。只应由 JwtAuthenticationFilter 调用。 */
    public static void set(LoginUser user) {
        HOLDER.set(user);
    }

    /** 取当前登录人，未登录返回 {@code null}。 */
    public static LoginUser get() {
        return HOLDER.get();
    }

    /**
     * 取当前登录人，未登录直接抛 10002。
     *
     * <p>用在"接口已被安全层保护、进到这里必然有登录人"的场景。
     * 如果这里抛了异常，说明 {@code SecurityConfig} 的放行白名单配漏了 —— 那是个 bug，
     * 让它以 401 暴露出来，比返回 {@code null} 然后在别处 NPE 好定位得多。
     */
    public static LoginUser require() {
        LoginUser user = HOLDER.get();
        if (user == null) {
            throw new BizException(ResultCode.UNAUTHORIZED, "未获取到登录信息，请重新登录");
        }
        return user;
    }

    /** 取当前登录人 ID，未登录抛 10002。 */
    public static Long currentUserId() {
        return require().id();
    }

    /** 清理。必须在请求结束时调用，否则线程复用时会把登录人带给下一个请求。 */
    public static void clear() {
        HOLDER.remove();
    }
}
