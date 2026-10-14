package com.itwangkai.kb.security;

import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.InternalProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * {@code /internal/**} 的共享密钥闸门（文档 §1.1、§1.2、§3.7）。
 *
 * <p>Python（{@code kb-ai}）解析/向量化完成后回调 {@code /internal/ai/callback/**} 通知 Java
 * 流转状态。这条路径的调用方是<b>服务</b>不是用户，所以不适合用 JWT，
 * 文档 §1.2 约定用 {@code X-Internal-Token} 共享密钥，与 JWT 体系隔离。
 *
 * <p>落地之前 {@code SecurityConfig} 里 {@code /internal/**} 是 {@code denyAll}
 * （宁可暂时不可用，也不能提前敞开一个无鉴权的内部入口），现在由本类接手。
 *
 * <p><b>几个刻意的决定：</b>
 *
 * <p><b>1) 用过滤器，不用 {@code @PreAuthorize}。</b>
 * 方法级鉴权的前提是 {@code SecurityContext} 里有人 —— 而这里根本没有主体，
 * 调用方是个没有身份的进程。过滤器还有一层好处：密钥不对的请求压根进不了
 * DispatcherServlet，不会在 Controller 里被任何写法绕过。
 *
 * <p><b>2) 拒绝用 401（{@link ResultCode#UNAUTHORIZED}），文案覆盖成"内部接口凭据缺失或无效"。</b>
 * 按 RFC 7235，缺凭据 / 凭据错误就是 401（"没能证明你是谁"），403 的含义是
 * "知道你是谁，但你不能干这个"—— 这里从来没能证明调用方是谁，用 403 不准确。
 * 代价要知道：前端 {@code api/http.js} 把 401 当"登录态失效"会清 token 并跳登录页，
 * 所以<b>前端永远不许调 {@code /internal/**}</b>（它只走 {@code /api/**}）。
 * 真要出现，那是设计错误，不是这里的问题。
 *
 * <p><b>3) 常量时间比较。</b>用 {@link MessageDigest#isEqual} 而不是
 * {@code String.equals} —— 后者逐字符比对、发现不同就返回，理论上留下时序侧信道。
 * 对这种场景那点差别多半只是理论性的，但换一下是零成本。
 *
 * <p><b>4) 密钥缺失/过短 → 启动失败；等于仓库默认值 → WARN。</b>
 * 两种静默都不行：放行等于任何能碰到 8081 的人都能伪造回调（把文档状态直接改成 READY）；
 * 一律拒绝又退化成原来的 denyAll、功能不可用。所以起不来更好。
 * 而"等于仓库里的开发默认值"只告警不拒绝 —— 本地开发要能一键跑起来（同 {@code JwtTokenProvider}）。
 *
 * <p><b>5) 绝不打日志记录密钥值。</b>只记"带没带"和请求路径。密钥进日志就等于泄漏。
 *
 * <p><b>6) 路径判定必须和 {@code SecurityConfig} 用同一套匹配器。</b>
 * 见 {@link #INTERNAL_PATTERN} 的注释 —— 两处一旦对"什么算内部路径"有分歧，
 * 分歧方向是致命的。
 *
 * <p><b>注意别再被注册进 Servlet 过滤链。</b>它是个 {@code Filter} Bean，Spring Boot 默认会
 * 把它也注册到 Servlet 链上，导致同一个请求被处理两次。{@code SecurityConfig} 里的
 * {@code FilterRegistrationBean} 用 {@code setEnabled(false)} 挡掉了那次多余注册。
 */
@Slf4j
@Component
public class InternalTokenFilter extends OncePerRequestFilter {

    /** 请求头名。文档 §1.2 定死，<b>不做成可配置</b> —— 换个名字 Python 侧就是静默 401。 */
    public static final String HEADER = "X-Internal-Token";

    /**
     * 最短密钥长度（字节）。
     *
     * <p>这不是密码学要求（这里做的是字符串比对，不是 HMAC），而是"别用 {@code 123456}"：
     * 短串可以被在线穷举，而这条路径的后果是别人能直接改写文档状态。16 字节留了余量。
     */
    private static final int MIN_TOKEN_BYTES = 16;

    /**
     * {@code application-dev.yml} 里那个公开的开发默认密钥。
     * 必须与仓库里提交的值<b>完全一致</b>，改动时两边一起改（同 {@code JwtTokenProvider} 的做法）。
     */
    private static final String DEV_DEFAULT_TOKEN =
            "kb-platform-dev-only-internal-token-please-replace-0123456789";

    /**
     * 「这条请求算不算内部路径」的判据。
     *
     * <p><b>别换成手写 {@code uri.startsWith("/internal/")}。</b>这里用的是
     * {@code SecurityConfig} 里 {@code .requestMatchers("/internal/**")} 同一套
     * {@link PathPatternRequestMatcher}，两处应当永远给出同样的答案。
     * 手写判断会出现分歧（尾部斜杠、{@code %2F} 编码、大小写、{@code ;jsessionid} 之类），
     * 而分歧的方向是致命的：Security 认为"这是内部路径"把它放行（{@code permitAll}），
     * 这里却认为"不是"跳过校验 —— 那就等于完全没有鉴权。
     */
    private static final RequestMatcher INTERNAL_PATTERN =
            PathPatternRequestMatcher.withDefaults().matcher("/internal/**");

    private final SecurityResponseWriter writer;

    /** 预期密钥的字节数组。在构造器里算好，避免每个请求重复编码。 */
    private final byte[] expectedToken;

    public InternalTokenFilter(InternalProperties properties, SecurityResponseWriter writer) {
        this.writer = writer;
        this.expectedToken = validate(properties.getToken());
    }

    /**
     * 校验并编码密钥。不合法就<b>启动失败</b>（见类注释 4)）。
     */
    private static byte[] validate(String token) {
        if (!StringUtils.hasText(token)) {
            throw new IllegalStateException(
                    "未配置 kb.internal.token。/internal/** 是 Python 回调入口，"
                            + "没有密钥就只能全拒。开发环境在 application-dev.yml 里配，"
                            + "或在启动前设环境变量 KB__INTERNAL__TOKEN");
        }
        byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_TOKEN_BYTES) {
            throw new IllegalStateException(
                    "kb.internal.token 太短：当前 " + bytes.length + " 字节，至少需要 "
                            + MIN_TOKEN_BYTES + " 字节（按 UTF-8 字节数算，不是字符数）");
        }
        if (DEV_DEFAULT_TOKEN.equals(token)) {
            log.warn("kb.internal.token 仍是仓库里的开发默认值 —— 该值已公开，"
                    + "任何能访问该端口的人都能伪造 Python 回调（例如把文档状态直接改成 READY）。"
                    + "任何对外可访问的环境都必须覆盖它：设环境变量 KB__INTERNAL__TOKEN，"
                    + "或写进不进仓库的 application-local.yml。");
        }
        return bytes;
    }

    /** 只对 {@code /internal/**} 生效，其余请求原样放过（见 {@link #INTERNAL_PATTERN}）。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !INTERNAL_PATTERN.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String presented = request.getHeader(HEADER);

        if (presented == null || presented.isBlank()
                || !MessageDigest.isEqual(expectedToken, presented.trim().getBytes(StandardCharsets.UTF_8))) {
            // 【不要打密钥值】。用 getRequestURI() 而不是 getServletPath()：前者是原始（未解码）
            // 的路径，带换行的输入在里面仍是 %0D%0A，不会被当成真换行拼出假日志行。
            log.warn("拒绝内部调用：{} {}（{}）", request.getMethod(), request.getRequestURI(),
                    presented == null ? "未带 " + HEADER : "凭据不匹配");
            writer.write(response, ResultCode.UNAUTHORIZED, "内部接口凭据缺失或无效");
            return;
        }

        filterChain.doFilter(request, response);
    }
}
