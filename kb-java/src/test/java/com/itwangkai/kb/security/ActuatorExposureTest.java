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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * actuator 的暴露面契约：<b>只留 health 一个探针，组件明细只给 KB_ADMIN</b>。
 *
 * <p>用真容器 + 真 HTTP（{@code RANDOM_PORT}），不是 MockMvc。
 * 原因是这几条断言的对象是「过滤器链 + 授权规则 + actuator 自己的 show-details 判定」
 * 三者叠加后的结果，只测其中一环会给出虚假的安心感。
 *
 * <p>库走 H2 内存库（{@code mpendemo} profile），不依赖本机 MySQL、不碰真实数据。
 *
 * <p><b>背景（实测 2026-10-11，收口之前）</b>：
 * <ul>
 *   <li>匿名 {@code GET /actuator/health} → 200，而且把 {@code components} 一起吐出来，
 *       其中 {@code diskSpace.details.path} 是部署目录的绝对路径
 *       （当时是 {@code F:\AllBigProject\kb-platform\kb-java\.}）。</li>
 *   <li>匿名 {@code GET /actuator}（索引页）→ 200。因为
 *       {@code SecurityConfig} 的兜底是 {@code .anyRequest().permitAll()}。</li>
 *   <li>{@code /actuator/env} → 404，但那是**没注册**，不是被拦住；
 *       {@code exposure.include} 一旦被改成 {@code *}，它就会立刻匿名可读。</li>
 * </ul>
 * 所以这里既断「结果」，也断「不依赖 {@code exposure.include}」——
 * 后者见 {@link ActuatorWildcardExposureTest}。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("mpdemo")
@DisplayName("actuator 暴露面：只留 health 探针，组件明细限 KB_ADMIN")
class ActuatorExposureTest {

    @Autowired
    private JwtTokenProvider tokenProvider;

    @Autowired
    private Environment environment;

    private ActuatorHttp http;

    @BeforeEach
    void setUp() {
        http = new ActuatorHttp(environment.getRequiredProperty("local.server.port", Integer.class));
    }

    private String tokenOf(String... roles) {
        return tokenProvider.issue(new LoginUser(1L, "tester", "测试账号", 1L, List.of(roles))).token();
    }

    @Test
    @DisplayName("匿名打 /actuator/health：200，但只有 status，没有 components")
    void anonymousHealthExposesStatusOnly() throws Exception {
        ActuatorHttp.Resp resp = http.get("/actuator/health");

        assertThat(resp.status()).as("探针必须留给运维，不能要 token").isEqualTo(200);
        assertThat(resp.body()).contains("\"status\":\"UP\"");
        assertThat(resp.body()).as("组件明细属于运维信息，不该给匿名请求").doesNotContain("components");
    }

    @Test
    @DisplayName("匿名响应里不含部署目录（收口前 diskSpace.path 会泄漏它）")
    void anonymousHealthDoesNotLeakDeployPath() throws Exception {
        ActuatorHttp.Resp resp = http.get("/actuator/health");

        assertThat(resp.body()).doesNotContain("AllBigProject");
        assertThat(resp.body()).doesNotContain("diskSpace");
    }

    @Test
    @DisplayName("带 KB_ADMIN 的 token：能看到 db / diskSpace 组件明细")
    void adminSeesComponentDetails() throws Exception {
        ActuatorHttp.Resp resp = http.get("/actuator/health", tokenOf(LoginUser.ROLE_ADMIN));

        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body()).contains("components");
        assertThat(resp.body()).contains("\"db\"");
    }

    @Test
    @DisplayName("普通登录用户看不到组件明细：判定依据是角色，不是「登录了就给」")
    void plainUserSeesStatusOnly() throws Exception {
        ActuatorHttp.Resp resp = http.get("/actuator/health", tokenOf(LoginUser.ROLE_USER));

        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body()).contains("\"status\":\"UP\"");
        assertThat(resp.body()).doesNotContain("components");
    }

    @Test
    @DisplayName("匿名打 /actuator 索引页：401（安全层拒绝，而不是「碰巧没注册」）")
    void anonymousActuatorIndexIsDenied() throws Exception {
        assertThat(http.get("/actuator").status()).isEqualTo(401);
    }

    @Test
    @DisplayName("/actuator/env：匿名 401、带了管理员的 token 也 403")
    void envIsDeniedForEveryone() throws Exception {
        assertThat(http.get("/actuator/env").status()).as("匿名").isEqualTo(401);
        assertThat(http.get("/actuator/env", tokenOf(LoginUser.ROLE_ADMIN)).status())
                .as("已登录但被显式拒绝").isEqualTo(403);
    }

    @Test
    @DisplayName("没误伤业务链路：/api/health 免鉴权仍 200，/api/auth/me 匿名仍 401")
    void businessPathsAreUnaffected() throws Exception {
        assertThat(http.get("/api/health").status()).isEqualTo(200);
        assertThat(http.get("/api/auth/me").status()).isEqualTo(401);
    }
}
