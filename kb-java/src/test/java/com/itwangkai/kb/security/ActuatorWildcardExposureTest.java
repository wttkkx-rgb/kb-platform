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
 * 反着证一遍：<b>把 actuator 全部暴露出来，安全层照样拦得住</b>。
 *
 * <p>这一条才是「收口」真正想要的性质。只测 {@link ActuatorExposureTest} 的话，
 * 断言全绿也可能只是因为 {@code exposure.include: health} 把端点藏起来了 ——
 * 一旦有人把那行改成 {@code *}，绿变红之前不会有任何征兆。
 *
 * <p>做法是把 {@code management.endpoints.web.exposure.include} 覆盖成 {@code *}
 * （测试属性优先级高于 {@code application.yml}），等价于「端点全都注册了」这个最坏情况，
 * 再要求安全层给出同样的 401 / 403。
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.endpoints.web.exposure.include=*")
@ActiveProfiles("mpdemo")
@DisplayName("actuator 全暴露时，安全层仍然拦得住（不依赖 exposure 白名单）")
class ActuatorWildcardExposureTest {

    @Autowired
    private JwtTokenProvider tokenProvider;

    @Autowired
    private Environment environment;

    private ActuatorHttp http;

    private String adminToken;

    @BeforeEach
    void setUp() {
        http = new ActuatorHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        adminToken = tokenProvider
                .issue(new LoginUser(1L, "tester", "测试账号", 1L, List.of(LoginUser.ROLE_ADMIN)))
                .token();
    }

    @Test
    @DisplayName("前提：这一轮 /actuator/env 真的已经注册了（不是靠 404 蒙混过关）")
    void envIsActuallyRegisteredInThisContext() throws Exception {
        ActuatorHttp.Resp resp = http.get("/actuator/env", adminToken);

        // 状态是 403 而不是 404：说明请求**到达了端点**、是被授权规则挡下的。
        // 若哪天这条变成 404，说明 exposure=* 没生效，下面几条断言就失去意义了。
        assertThat(resp.status()).as("403 = 端点存在但被拒；404 会让这个测试失去意义").isEqualTo(403);
    }

    @Test
    @DisplayName("全暴露时 /actuator/env：匿名 401、带 token 403")
    void envStillDenied() throws Exception {
        assertThat(http.get("/actuator/env").status()).isEqualTo(401);
        assertThat(http.get("/actuator/env", adminToken).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("全暴露时 /actuator/beans、/actuator/configprops 同样拦得住")
    void otherSensitiveEndpointsStillDenied() throws Exception {
        for (String path : List.of("/actuator/beans", "/actuator/configprops", "/actuator/mappings")) {
            assertThat(http.get(path).status()).as("%s 匿名", path).isEqualTo(401);
            assertThat(http.get(path, adminToken).status()).as("%s 带 token", path).isEqualTo(403);
        }
    }

    @Test
    @DisplayName("全暴露不影响 health：匿名仍是 200 且只有 status")
    void healthStaysUsable() throws Exception {
        ActuatorHttp.Resp resp = http.get("/actuator/health");

        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body()).doesNotContain("components");
    }
}
