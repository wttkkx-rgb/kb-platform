package com.itwangkai.kb.security;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 解析 {@code Authorization: Bearer <jwt>}，把登录人写进 Spring Security 上下文与 {@link UserContext}。
 *
 * <p>三个关键设计：
 *
 * <p><b>1) 校验失败不抛异常，只记一个请求属性。</b>
 * 未登录 ≠ 出错。这里放行让后续的 {@code authorizeHttpRequests} 决定要不要拦；
 * 需要拦时由 {@link RestAuthenticationEntryPoint} 输出统一的 401 响应体。
 * 如果把 {@code ExpiredJwtException} 直接抛出去，会被全局异常处理器兜成 500「系统繁忙」，
 * 前端就永远做不了"登录过期自动跳登录页"。
 *
 * <p><b>2) 角色加 {@code ROLE_} 前缀。</b>
 * Spring Security 的 {@code hasRole('KB_ADMIN')} 内部会自动补 {@code ROLE_} 前缀去比对，
 * 所以 authority 必须存成 {@code ROLE_KB_ADMIN}。这里不加前缀，{@code @PreAuthorize}
 * 就会永远返回 403，而且不会有任何报错提示 —— 属于很难查的那类问题。
 *
 * <p><b>3) {@code finally} 里清 {@link UserContext}。</b>
 * Tomcat 线程复用，不清就会把登录人带给下一个请求（与 traceId 同理，但后果更严重：会造成越权）。
 *
 * <p><b>注意别再被注册进 Servlet 过滤链。</b>
 * 它是个 {@code Filter} Bean，Spring Boot 默认会把它也注册到 Servlet 链上，导致同一个请求
 * 被处理两次（一次在 Security 链内、一次在链尾）。{@code SecurityConfig} 里的
 * {@code FilterRegistrationBean} 用 {@code setEnabled(false)} 挡掉了那次多余注册。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    /** 校验失败的原因，供 {@link RestAuthenticationEntryPoint} 拼提示文案 */
    public static final String AUTH_ERROR_ATTR = "kb.auth.error";

    private static final String HEADER = "Authorization";
    private static final String PREFIX = "Bearer ";

    /** Spring Security 要求角色 authority 带这个前缀，见类注释 2) */
    private static final String ROLE_PREFIX = "ROLE_";

    private final JwtTokenProvider tokenProvider;
    private final TokenBlacklist blacklist;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        try {
            authenticate(request);
            filterChain.doFilter(request, response);
        } finally {
            UserContext.clear();
        }
    }

    private void authenticate(HttpServletRequest request) {
        String token = resolveToken(request);
        if (token == null) {
            // 没带 token 不算错误：登录接口自己就不需要。是否放行交给 Security 的规则决定。
            return;
        }

        try {
            JwtTokenProvider.ParsedToken parsed = tokenProvider.parse(token);

            if (blacklist.isJtiRevoked(parsed.jti())) {
                // 用户点了退出登录，这个 token 已作废
                request.setAttribute(AUTH_ERROR_ATTR, "登录状态已失效，请重新登录");
                return;
            }
            if (blacklist.isUserRevoked(parsed.user().id())) {
                // 两种来源：账号被禁用；或部门/角色被改动（旧 token 里的 deptId 已失效，必须重新登录）
                request.setAttribute(AUTH_ERROR_ATTR, "登录状态已失效，请重新登录");
                return;
            }

            LoginUser user = parsed.user();
            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(user, null, authorities(user));
            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            UserContext.set(user);

        } catch (JwtException | IllegalArgumentException e) {
            // 过期 / 签名错 / 格式错 / subject 不是数字。只记类型不记原文，避免把 token 写进日志。
            log.debug("token 未通过校验：{}", e.getClass().getSimpleName());
            request.setAttribute(AUTH_ERROR_ATTR, "登录已过期，请重新登录");
        }
    }

    private static List<GrantedAuthority> authorities(LoginUser user) {
        return user.roles().stream()
                .map(r -> (GrantedAuthority) new SimpleGrantedAuthority(ROLE_PREFIX + r))
                .toList();
    }

    private static String resolveToken(HttpServletRequest request) {
        String header = request.getHeader(HEADER);
        if (!StringUtils.hasText(header) || !header.startsWith(PREFIX)) {
            return null;
        }
        String token = header.substring(PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }
}
