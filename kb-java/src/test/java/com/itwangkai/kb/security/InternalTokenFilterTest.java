package com.itwangkai.kb.security;

import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.InternalProperties;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link InternalTokenFilter} 的纯逻辑测试：<b>不起容器</b>，直接 new 出过滤器 + Mock 请求。
 *
 * <p>为什么单开一个单测（真机链路已经由 {@code InternalTokenWebTest} 覆盖）：
 * 这里要钉的是三件在真机测试里很别扭的事 ——
 * <ol>
 *   <li><b>启动期 fail-fast</b>：密钥缺失/过短必须抛异常。真机测试只能证明"配好了能跑"，
 *       证明不了"没配会怎样"。</li>
 *   <li><b>路径判定</b>：非 {@code /internal/**} 的请求必须被原样放过（不误伤业务链路）。</li>
 *   <li><b>拒绝/放行的边界</b>：多一个空格、大小写不同、前后缀不同的密钥都要被拒。</li>
 * </ol>
 */
@DisplayName("InternalTokenFilter：/internal/** 的共享密钥闸门（纯逻辑）")
class InternalTokenFilterTest {

    private static final String TOKEN = "test-internal-token-0123456789";

    private static final String INTERNAL_PATH = "/internal/ai/callback/retrieval-log";

    // ---------- 1) 启动期校验 ----------

    @Test
    @DisplayName("没配密钥：启动就失败，不静默放行（否则任何人都能伪造 Python 回调）")
    void nullTokenFailsFast() {
        assertThatThrownBy(() -> newFilter(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kb.internal.token");
    }

    @Test
    @DisplayName("密钥是空白串：同样启动失败（空白串不是「配了」）")
    void blankTokenFailsFast() {
        assertThatThrownBy(() -> newFilter("   "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kb.internal.token");
    }

    @Test
    @DisplayName("密钥太短：启动失败，并报出实际字节数")
    void shortTokenFailsFast() {
        assertThatThrownBy(() -> newFilter("1234567890"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("太短")
                .hasMessageContaining("10 字节");
    }

    @Test
    @DisplayName("长度按 UTF-8 字节数算：7 个中文字符 = 21 字节，够长（不会被误判）")
    void lengthIsCountedInUtf8Bytes() {
        // 21 字节 >= 16，构造不该抛异常。用中文只是为了说明"不是按字符数算"。
        assertThat(newFilter("企业内部回调密钥")).isNotNull();
    }

    // ---------- 2) 拒绝路径 ----------

    @Test
    @DisplayName("没带 X-Internal-Token：401 + 10002，且请求不往下传")
    void missingHeaderIsRejected() throws Exception {
        Outcome out = call(INTERNAL_PATH, null);

        assertThat(out.forwarded()).as("密钥不对就不该进 DispatcherServlet").isFalse();
        assertThat(out.status()).isEqualTo(401);
        assertThat(out.writer().code()).isEqualTo(ResultCode.UNAUTHORIZED);
        assertThat(out.writer().message()).isEqualTo("内部接口凭据缺失或无效");
    }

    @Test
    @DisplayName("密钥不对：同样是 401（不区分「没带」和「带错」，别给爆破者反馈）")
    void wrongTokenIsRejected() throws Exception {
        Outcome out = call(INTERNAL_PATH, "not-the-right-token-0123456789");

        assertThat(out.forwarded()).isFalse();
        assertThat(out.status()).isEqualTo(401);
    }

    @Test
    @DisplayName("空串请求头：当「没带」处理，401")
    void emptyHeaderIsRejected() throws Exception {
        Outcome out = call(INTERNAL_PATH, "   ");

        assertThat(out.forwarded()).isFalse();
        assertThat(out.status()).isEqualTo(401);
    }

    @Test
    @DisplayName("只差一个字符也要拒：前缀相同不算通过")
    void prefixOfCorrectTokenIsRejected() throws Exception {
        Outcome out = call(INTERNAL_PATH, TOKEN.substring(0, TOKEN.length() - 1));

        assertThat(out.forwarded()).isFalse();
        assertThat(out.status()).isEqualTo(401);
    }

    @Test
    @DisplayName("大小写不同要拒：密钥比对是大小写敏感的")
    void caseMismatchIsRejected() throws Exception {
        Outcome out = call(INTERNAL_PATH, TOKEN.toUpperCase());

        assertThat(out.forwarded()).isFalse();
        assertThat(out.status()).isEqualTo(401);
    }

    // ---------- 3) 放行路径 ----------

    @Test
    @DisplayName("密钥正确：放行给后续处理，本过滤器不写任何响应")
    void correctTokenIsForwarded() throws Exception {
        Outcome out = call(INTERNAL_PATH, TOKEN);

        assertThat(out.forwarded()).isTrue();
        assertThat(out.writer().used()).as("放行时不该碰响应").isFalse();
        assertThat(out.status()).as("MockHttpServletResponse 的默认状态码").isEqualTo(200);
    }

    @Test
    @DisplayName("密钥两端有空格：trim 后相同即通过（HTTP 头的值确实会被带上空格）")
    void surroundingWhitespaceIsTrimmed() throws Exception {
        Outcome out = call(INTERNAL_PATH, "  " + TOKEN + "  ");

        assertThat(out.forwarded()).isTrue();
    }

    @Test
    @DisplayName("另一个内部端点同样受管（/internal/ai/callback/ingest）")
    void secondInternalEndpointIsAlsoGuarded() throws Exception {
        assertThat(call("/internal/ai/callback/ingest", null).status()).isEqualTo(401);
        assertThat(call("/internal/ai/callback/ingest", TOKEN).forwarded()).isTrue();
    }

    // ---------- 4) 不能误伤 ----------

    @Test
    @DisplayName("业务路径不归它管：/api/** 不带内部密钥也照常往下走（该由 JWT 决定）")
    void businessPathIsNotFiltered() throws Exception {
        Outcome out = call("/api/kb", null);

        assertThat(out.forwarded()).as("/api/** 的鉴权是 JwtAuthenticationFilter 的事").isTrue();
        assertThat(out.writer().used()).isFalse();
    }

    @Test
    @DisplayName("前缀相近但不是内部路径（/internally、/internal-x）不归它管")
    void lookalikePathsAreNotFiltered() throws Exception {
        assertThat(call("/internally/check", null).forwarded()).isTrue();
        assertThat(call("/internal-x/check", null).forwarded()).isTrue();
    }

    // ---------- 辅助 ----------

    /** 一次调用的结果：HTTP 状态、请求有没有被往下传、以及被写进响应的错误码。 */
    private record Outcome(int status, boolean forwarded, CapturingWriter writer) {
    }

    /**
     * 把 {@link SecurityResponseWriter} 的"写响应"那一步截下来。
     *
     * <p>这样断言直接落在<b>错误码</b>上，不牵扯 Jackson 序列化细节 ——
     * 序列化正确性由 {@code InternalTokenWebTest}（真容器 + 真 HTTP）负责，
     * 这里再测一遍只是重复。
     */
    private static final class CapturingWriter extends SecurityResponseWriter {

        private ResultCode code;
        private String message;
        private boolean used;

        CapturingWriter() {
            // 父类构造器要求一个 ObjectMapper，这里根本用不到（已覆盖全部 write 方法）。
            super(null);
        }

        @Override
        public void write(HttpServletResponse response, ResultCode code) {
            record(response, code, code.getMessage());
        }

        @Override
        public void write(HttpServletResponse response, ResultCode code, String message) {
            record(response, code, message);
        }

        private void record(HttpServletResponse response, ResultCode code, String message) {
            // 【别漏掉这一行】真实实现里状态码就是在这里写下去的（SecurityResponseWriter.write）。
            // 替身只"记下错误码"而不改状态码的话，Mock 响应会永远停在默认的 200，
            // 于是所有 `status() == 401` 的断言都在测一个和被测代码无关的常量。
            response.setStatus(code.getHttpStatus());
            this.used = true;
            this.code = code;
            this.message = message;
        }

        ResultCode code() {
            return code;
        }

        String message() {
            return message;
        }

        boolean used() {
            return used;
        }
    }

    private static InternalTokenFilter newFilter(String token) {
        InternalProperties properties = new InternalProperties();
        properties.setToken(token);
        return new InternalTokenFilter(properties, new CapturingWriter());
    }

    private static Outcome call(String path, String presentedToken) throws Exception {
        CapturingWriter writer = new CapturingWriter();
        InternalTokenFilter filter = new InternalTokenFilter(propertiesWith(TOKEN), writer);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        // 【必须两个都设】真机上 Tomcat 对 `/*` 映射的 DispatcherServlet 会同时给出
        // requestURI 与 servletPath；Mock 对象默认只有 requestURI 有值，servletPath 是空串。
        // 只设一个的话，过滤器内部的 PathPatternRequestMatcher 有可能匹配不上，
        // 于是每个请求都被 shouldNotFilter 放过 —— 那会让整组断言变成空转（永远绿）。
        request.setRequestURI(path);
        request.setServletPath(path);
        if (presentedToken != null) {
            request.addHeader(InternalTokenFilter.HEADER, presentedToken);
        }

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);

        return new Outcome(response.getStatus(), chain.getRequest() != null, writer);
    }

    private static InternalProperties propertiesWith(String token) {
        InternalProperties properties = new InternalProperties();
        properties.setToken(token);
        return properties;
    }
}
