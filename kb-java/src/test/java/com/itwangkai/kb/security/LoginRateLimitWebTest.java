package com.itwangkai.kb.security;

import com.itwangkai.kb.modules.user.entity.SysUser;
import com.itwangkai.kb.modules.user.mapper.SysUserMapper;
import com.itwangkai.kb.modules.user.service.DeptService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 登录限流的 HTTP 契约：真容器 + 真过滤器链 + 真 {@code Result} 序列化。
 *
 * <p>为什么要有这一层（而不是只有 {@link LoginRateLimiterTest}）：单元测试证明的是
 * "限流器逻辑对"，这里要证明的是"真的接上了" —— Controller 有没有把 IP 传下去、
 * Service 有没有在查库<b>之前</b>判、失败时有没有记账、成功时有没有清零、
 * 以及最终落到响应体上是不是文档 §1.4 要求的 {@code HTTP 200 + code 10005}。
 * 这四件事任何一件漏掉，单元测试都是全绿的。
 *
 * <p>库用 H2（{@code mpendemo} profile），且把 {@link SysUserMapper} 换成 mock：
 * 让 {@code selectOne} 返回 null 就等于"账号不存在"，登录必然失败，
 * 于是不需要任何真实数据就能反复触发失败路径。
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "kb.login-rate-limit.max-failures-per-account=3",
                "kb.login-rate-limit.account-window-seconds=300",
                "kb.login-rate-limit.max-failures-per-ip=4",
                "kb.login-rate-limit.ip-window-seconds=300",
        })
@ActiveProfiles("mpdemo")
@DisplayName("登录限流的 HTTP 契约：10005 / HTTP 200 / 文案可区分维度")
class LoginRateLimitWebTest {

    private static final String LOGIN = "/api/auth/login";

    /** 密码长度必须过 Bean Validation（6~64），否则先拿到的会是 10001，测不到限流 */
    private static final String WRONG_PASSWORD = "wrong-password-123";

    @Autowired
    private Environment environment;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private SysUserMapper userMapper;

    @MockitoBean
    private DeptService deptService;

    private TestHttp http;

    @BeforeEach
    void setUp() {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
    }

    private static String body(String username) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + WRONG_PASSWORD + "\"}";
    }

    /** 每个用例用一个独立的 X-Real-IP，避免 IP 维度互相污染（阈值只有 4） */
    private TestHttp.Resp loginFail(String username, String fakeIp) throws Exception {
        return http.postJson(LOGIN, body(username), Map.of("X-Real-IP", fakeIp));
    }

    @Test
    @DisplayName("未达阈值时还是原来的 10002，限流不该误伤正常失败")
    void belowThresholdStillPlainUnauthorized() throws Exception {
        TestHttp.Resp resp = loginFail("alice", "10.10.0.1");

        // 注意这里是 401 而不是 200：文档 §1.4 给 10002 定的 HTTP 是 401，
        // 只有 10005 被定成 200。同一个接口上两种失败对应两种协议状态，这是文档的原样规定
        // （前端 http.js 里也因此特意把 /api/auth/login 的 401 排除在"登录态失效"之外，
        // 否则用户输错密码会被当场踢回登录页、看不到"用户名或密码错误"）。
        assertThat(resp.status()).isEqualTo(401);
        assertThat(resp.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("账号维度：连续失败 3 次后，第 4 次是 10005，HTTP 仍是 200")
    void accountDimensionBlocks() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(loginFail("bob", "10.10.0.2").body())
                    .as("第 %d 次失败应该还是 10002", i + 1)
                    .contains("\"code\":10002");
        }

        TestHttp.Resp blocked = loginFail("bob", "10.10.0.2");

        assertThat(blocked.status()).as("文档 §1.4 把 10005 的 HTTP 固定为 200").isEqualTo(200);
        assertThat(blocked.body()).contains("\"code\":10005");
        assertThat(blocked.body()).contains("该账号");
    }

    @Test
    @DisplayName("IP 维度：同一来源换个账号继续试，也拦得住（提示文案与账号维度不同）")
    void ipDimensionBlocks() throws Exception {
        // 一个独立 IP，用 4 个**不同**账号把额度用光（每个账号只失败 1 次，账号维度远没到）
        for (int i = 0; i < 4; i++) {
            assertThat(loginFail("spray" + i, "10.10.0.3").body())
                    .as("第 %d 次还是 10002", i + 1)
                    .contains("\"code\":10002");
        }

        TestHttp.Resp ipBlocked = loginFail("spray9", "10.10.0.3");
        assertThat(ipBlocked.status()).isEqualTo(200);
        assertThat(ipBlocked.body()).contains("\"code\":10005");
        assertThat(ipBlocked.body()).as("维度=IP").contains("当前网络");
        assertThat(ipBlocked.body()).as("不该混进账号维度的文案").doesNotContain("该账号");

        // 换一个干净 IP，把同一个账号打满，拿账号维度的文案做对照
        for (int i = 0; i < 3; i++) {
            loginFail("sameperson", "10.10.0.5");
        }
        TestHttp.Resp accountBlocked = loginFail("sameperson", "10.10.0.5");
        assertThat(accountBlocked.body()).contains("\"code\":10005");
        assertThat(accountBlocked.body()).as("维度=账号").contains("该账号");
        assertThat(accountBlocked.body()).doesNotContain("当前网络");
    }

    @Test
    @DisplayName("登录成功会清掉该账号的失败计数（否则用户会把自己锁死）")
    void successResetsAccountCounter() throws Exception {
        SysUser user = new SysUser();
        user.setId(100L);
        user.setUsername("carol");
        user.setNickname("卡罗");
        user.setDeptId(1000L);
        user.setRoles("USER");
        user.setStatus(SysUser.STATUS_ENABLED);
        user.setPassword(passwordEncoder.encode("RightPass123"));

        // 先失败 2 次（阈值 3，还没到）
        when(userMapper.selectOne(any())).thenReturn(null);
        for (int i = 0; i < 2; i++) {
            assertThat(loginFail("carol", "10.10.0.6").body()).contains("\"code\":10002");
        }

        // 成功登录一次
        when(userMapper.selectOne(any())).thenReturn(user);
        when(deptService.idToName()).thenReturn(Map.of(1000L, "总部"));
        TestHttp.Resp ok = http.postJson(LOGIN,
                "{\"username\":\"carol\",\"password\":\"RightPass123\"}",
                Map.of("X-Real-IP", "10.10.0.6"));
        assertThat(ok.body()).as("这一次必须登录成功").contains("\"code\":0");

        // 再失败 2 次：如果 recordSuccess 的调用被漏掉，这里第 1 次就会撞上 10005
        when(userMapper.selectOne(any())).thenReturn(null);
        for (int i = 0; i < 2; i++) {
            assertThat(loginFail("carol", "10.10.0.6").body())
                    .as("成功登录后计数应已清零，第 %d 次失败不该被限流", i + 1)
                    .contains("\"code\":10002");
        }
    }
}
