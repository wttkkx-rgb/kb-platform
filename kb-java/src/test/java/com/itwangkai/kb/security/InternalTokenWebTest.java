package com.itwangkai.kb.security;

import com.itwangkai.kb.common.context.LoginUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /internal/**} 的共享密钥闸门 —— <b>真容器 + 真 HTTP</b>（{@code RANDOM_PORT}），不是 MockMvc。
 *
 * <p>为什么不用 MockMvc：要断言的正是「过滤器链上的规则 + {@link InternalTokenFilter} +
 * ErrorResponse 兜底」三者叠加后的结果。只测其中一环会给出虚假的安心感
 * （{@code SecurityConfig} 里把 {@code /internal/**} 写错一处，MockMvc 的单点测试照样全绿）。
 *
 * <p>库走 H2 内存库（{@code mpdemo} profile），不依赖本机 MySQL、不碰真实数据。
 *
 * <p><b>#36/#37 的 Controller 还没落地</b>（那是 Step 2 的 {@code modules/internal}）。
 * 所以"密钥正确"的用例现在期望的是 <b>404「接口不存在或尚未实现」</b> ——
 * 它证明的是「<b>穿过了安全层</b>、进入了 MVC」，而不是「接口通了」。
 * 等 Controller 落地，这几条要相应改成 200，别把现在的期望当成业务契约。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("mpdemo")
@DisplayName("/internal/** 闸门：只有 X-Internal-Token 能过，JWT 过不了")
class InternalTokenWebTest {

    /** 必须与 {@code src/test/resources/application-mpdemo.yml} 里的 kb.internal.token 一致。 */
    private static final String INTERNAL_TOKEN = "kb-platform-test-only-internal-token-0123456789";

    private static final String RETRIEVAL_LOG = "/internal/ai/callback/retrieval-log";

    private static final String INGEST = "/internal/ai/callback/ingest";

    /** 回调请求体的具体字段不在这里断言（Controller 还没实现），给个最小合法 JSON 即可。 */
    private static final String BODY = "{}";

    @Autowired
    private JwtTokenProvider tokenProvider;

    @Autowired
    private Environment environment;

    private TestHttp http;

    @BeforeEach
    void setUp() {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
    }

    // ---------- 拒绝 ----------

    @Test
    @DisplayName("不带 X-Internal-Token：401 + 10002")
    void missingInternalTokenIs401() throws Exception {
        TestHttp.Resp resp = http.postJson(RETRIEVAL_LOG, BODY, Map.of());

        assertThat(resp.status()).isEqualTo(401);
        assertThat(resp.body()).contains("\"code\":10002");
        assertThat(resp.body()).contains("内部接口凭据缺失或无效");
        assertThat(resp.body()).as("响应体要和 /api/** 同构，否则 Python 侧解析不了").contains("traceId");
    }

    @Test
    @DisplayName("X-Internal-Token 写错：401（不是 403、更不是 500）")
    void wrongInternalTokenIs401() throws Exception {
        TestHttp.Resp resp = http.postJson(RETRIEVAL_LOG, BODY,
                Map.of(InternalTokenFilter.HEADER, "definitely-not-the-token-0123456789"));

        assertThat(resp.status()).isEqualTo(401);
        assertThat(resp.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("★ 拿一个合法的管理员 JWT 来打内部接口：照样 401（两套鉴权体系是隔离的）")
    void validJwtDoesNotOpenInternalEndpoints() throws Exception {
        String jwt = tokenProvider
                .issue(new LoginUser(1L, "admin", "管理员", 1000L, List.of(LoginUser.ROLE_ADMIN)))
                .token();

        TestHttp.Resp resp = http.postJson(RETRIEVAL_LOG, BODY, jwt, Map.of());

        assertThat(resp.status()).as("文档 §1.2：X-Internal-Token 与 JWT 体系隔离")
                .isEqualTo(401);
        assertThat(resp.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("两个内部端点都受管（ingest 也不能裸奔）")
    void ingestIsGuardedToo() throws Exception {
        assertThat(http.postJson(INGEST, BODY, Map.of()).status()).isEqualTo(401);
    }

    // ---------- 放行 ----------

    @Test
    @DisplayName("密钥正确：穿过安全层进入 MVC —— 现在是 404「接口不存在或尚未实现」（Controller 属 Step 2）")
    void correctInternalTokenPassesTheSecurityLayer() throws Exception {
        TestHttp.Resp resp = http.postJson(RETRIEVAL_LOG, BODY,
                Map.of(InternalTokenFilter.HEADER, INTERNAL_TOKEN));

        assertThat(resp.status())
                .as("不是 401 就说明过了闸门；404 是「路由还没实现」，不是被拒")
                .isEqualTo(404);
        assertThat(resp.body()).contains("\"code\":10004");
    }

    @Test
    @DisplayName("ingest 同样能穿过安全层（同样 404，等 Controller 落地）")
    void ingestAlsoPassesTheSecurityLayer() throws Exception {
        TestHttp.Resp resp = http.postJson(INGEST, BODY,
                Map.of(InternalTokenFilter.HEADER, INTERNAL_TOKEN));

        assertThat(resp.status()).isEqualTo(404);
    }

    // ---------- 不能误伤业务链路 ----------

    @Test
    @DisplayName("闸门不影响 /api/**：/api/health 匿名仍 200，/api/kb 匿名仍 401")
    void businessPathsAreUnaffected() throws Exception {
        assertThat(http.get("/api/health").status()).isEqualTo(200);
        assertThat(http.get("/api/kb").status()).as("业务接口的 401 来自 JWT 那条线").isEqualTo(401);
    }

    @Test
    @DisplayName("伪造的 X-Internal-Token 打业务接口没有副作用：/api/kb 仍按 JWT 判 401")
    void internalHeaderOnBusinessPathChangesNothing() throws Exception {
        TestHttp.Resp resp = http.get("/api/kb", null);

        // 上面那条已经证明了 401；这条专门确认"带上内部头也不会变成放行"。
        // TestHttp 的 get 不支持自定义头，这里用 POST 走同一个路径，只看状态码。
        TestHttp.Resp withHeader = http.postJson("/api/kb", BODY,
                Map.of(InternalTokenFilter.HEADER, INTERNAL_TOKEN));

        assertThat(resp.status()).isEqualTo(401);
        assertThat(withHeader.status())
                .as("内部密钥对 /api/** 毫无作用，它的身份仍然是「未登录」")
                .isEqualTo(401);
    }
}
