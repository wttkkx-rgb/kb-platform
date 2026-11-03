package com.itwangkai.kb.security;

import com.itwangkai.kb.config.properties.InternalProperties;
import com.itwangkai.kb.config.properties.JwtProperties;
import com.itwangkai.kb.config.properties.LoginRateLimitProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 安全配置：过滤链、放行白名单、密码编码器。
 *
 * <p><b>这里只有装配，没有业务逻辑</b>（文档 §5.2：{@code config/} 出现
 * {@code if (业务条件)} 就说明放错地方了）。
 *
 * <p>几个决定及理由：
 *
 * <p><b>无状态（STATELESS）+ 关掉表单登录/HTTP Basic/内置 logout。</b>
 * 这是纯 JWT 的 API 服务，不用 Session。留着内置 logout 会提供一个 {@code /logout} 页面，
 * 与文档 §3.1.2 的 {@code POST /api/auth/logout} 撞名且行为不同，容易误用。
 *
 * <p><b>CORS 关闭。</b>
 * 开发期前端走 Vite 代理（5173 → 8081），部署期走 nginx 同源反代，都不产生跨域。
 * 随手开一个 {@code allowedOrigins("*")} 只会白白放宽攻击面 —— 真要跨域时，
 * 应该按域名白名单精确配置，而不是图省事。
 *
 * <p><b>{@code /internal/**} 用共享密钥，不用 JWT。</b>
 * 那是 Python 回调用的路径（文档 §1.1、§3.7），调用方是服务不是用户，靠
 * {@code X-Internal-Token} 鉴权（文档 §1.2）。这里把它标成 {@code permitAll}，
 * 真正的校验在 {@link InternalTokenFilter} 里 —— <b>不要</b>改回 {@code authenticated()}：
 * 那样 Python 就得先想办法弄到一个用户 token，等于把两套体系搅在一起。
 *
 * <p><b>方法级鉴权开启（{@code @EnableMethodSecurity}）。</b>
 * 用户/部门的写操作要求 KB_ADMIN（文档 §3.2.2、§3.2.4~3.2.6 标注的"需 KB_ADMIN"），
 * 在 Controller 上用 {@code @PreAuthorize("hasRole('KB_ADMIN')")} 声明，比在
 * {@code SecurityConfig} 里堆一长串路径规则更清楚，也不容易漏。
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties({JwtProperties.class, LoginRateLimitProperties.class,
        InternalProperties.class})
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final InternalTokenFilter internalTokenFilter;
    private final RestAuthenticationEntryPoint authenticationEntryPoint;
    private final RestAccessDeniedHandler accessDeniedHandler;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .authorizeHttpRequests(auth -> auth
                        // 跨域预检不需要登录
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // 登录接口本身就是用来拿 token 的，不能要 token
                        .requestMatchers("/api/auth/login").permitAll()
                        // 退出登录也免鉴权 —— 三个理由：
                        // 1) 它必须能处理"token 已经过期/已作废"的情况。放在 authenticated() 里的话，
                        //    JwtAuthenticationFilter 会先把请求拦成 401（实测 2026-10-11：
                        //    连点两次退出，第二次返回 401「登录状态已失效」），
                        //    AuthServiceImpl.logout 里承诺的幂等根本执行不到；
                        //    用户在页面上挂了半天、token 过期后点"退出"，只会看到一条报错。
                        // 2) 退出的语义是"让这个 token 失效"，而这件事由请求里自带的 token 决定，
                        //    不需要先证明"你是谁" —— controller 自己解析 Bearer 并拉黑 jti。
                        // 3) 没有 token / token 是垃圾时，它什么都不做并返回成功，不泄漏任何信息。
                        .requestMatchers("/api/auth/logout").permitAll()
                        // 健康检查：前端概览页自检、运维探针都用它，且不暴露任何业务数据
                        .requestMatchers("/api/health").permitAll()
                        // actuator：只放行 health 探针，其余全部显式拒绝。
                        //
                        // 【为什么必须显式写 denyAll，而不是靠 application.yml 的 exposure.include】
                        // include 决定的是「端点注册不注册」（有没有），不是「谁能访问」。
                        // 实测（2026-10-11，收口前）：匿名 GET /actuator 索引页返回 **200** ——
                        // 因为它落到下面的 .anyRequest().permitAll()；
                        // 而 /actuator/env 返回 404 也只是「没注册」，不是被拦住。
                        // 把 include 临时改成 `*` 之后，匿名 GET /actuator/env 立刻变成 **200**，
                        // 即整个环境（含 kb.jwt.secret、数据库口令）匿名可读。
                        // 这两条现在有 ActuatorExposureTest / ActuatorWildcardExposureTest 钉着。
                        .requestMatchers("/actuator/health").permitAll()
                        .requestMatchers("/actuator", "/actuator/**").denyAll()
                        // 内部回调路径：鉴权靠 X-Internal-Token 共享密钥（文档 §1.2、§3.7），
                        // 与 JWT 体系隔离。规则写 permitAll，真正的闸门是 InternalTokenFilter
                        // （排在下面 addFilterBefore 里）。两者对"什么算内部路径"用的是
                        // 同一套 PathPatternRequestMatcher —— 改其中一处必须同时改另一处。
                        .requestMatchers("/internal/**").permitAll()
                        // 旧个人模型入口退役；平台配置在绑定请求参数前拒绝非管理员。
                        .requestMatchers("/api/user/ai-config", "/api/user/ai-config/**").denyAll()
                        .requestMatchers("/api/admin/ai-config", "/api/admin/ai-config/**").hasRole("KB_ADMIN")
                        // 其余业务接口一律要登录
                        .requestMatchers("/api/**").authenticated()
                        // 静态资源、错误页等
                        .anyRequest().permitAll())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(internalTokenFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    /**
     * 密码编码器。文档 §3.1.1 要求 BCrypt。
     *
     * <p>用默认强度（10）。强度每 +1，计算耗时翻倍：10 大约 50~100ms，
     * 对登录接口完全可接受；调到 14 会让登录明显变慢，而这个项目并不需要那种级别的抗爆破
     * （登录接口本身有限流兜底）。
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 阻止 {@link JwtAuthenticationFilter} 被<b>重复注册</b>。
     *
     * <p>它同时是个 {@code Filter} Bean，Spring Boot 默认会把所有 {@code Filter} Bean
     * 也注册到 Servlet 过滤链上，于是同一个请求会被处理两次：一次在 Security 链内部
     * （我们想要的），一次在链尾（多余的）。多余的这次危害不只是浪费 ——
     * 它在 Security 已经完成鉴权之后才跑，会把 {@code SecurityContext} 再写一遍，
     * 而且日志里同一次请求出现两遍，排查时非常容易误判。
     *
     * <p>{@code setEnabled(false)} 只关掉"自动注册"，不影响它被显式加进 Security 链。
     */
    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtAuthenticationFilterRegistration(
            JwtAuthenticationFilter filter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * 同理挡住 {@link InternalTokenFilter} 的重复注册。
     *
     * <p>它比 JWT 那个更需要注意：多注册的那一次排在 Security 链<b>之外</b>、
     * 且在 {@code TraceIdFilter} 之后的某个位置，届时被拒的响应会绕过 Security 链的
     * 顺序约定（虽然响应体还是同构的），日志里也会出现两条 "拒绝内部调用"。
     */
    @Bean
    public FilterRegistrationBean<InternalTokenFilter> internalTokenFilterRegistration(
            InternalTokenFilter filter) {
        FilterRegistrationBean<InternalTokenFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }
}
