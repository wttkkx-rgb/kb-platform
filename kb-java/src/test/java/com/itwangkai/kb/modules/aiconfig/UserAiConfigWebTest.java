package com.itwangkai.kb.modules.aiconfig;

import com.itwangkai.kb.security.TestHttp;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

/** 个人接口退役，原有的保存/探测回归已迁到 PlatformAiConfigWebTest。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
class UserAiConfigWebTest {
    @Autowired private Environment environment;
    @Autowired private ObjectMapper json;

    @Test
    @DisplayName("管理员、员工、匿名均不能继续使用旧个人模型接口")
    void legacyPersonalApiIsRetiredForEveryIdentity() throws Exception {
        var http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        for (String user : new String[] {"admin", "zhangsan", ""}) {
            String token = null;
            if (!user.isEmpty()) {
                var login = http.postJson("/api/auth/login",
                        json.writeValueAsString(Map.of("username", user, "password", "admin123456")), Map.of());
                assertThat(login.status()).as(login.body()).isEqualTo(200);
                token = json.readTree(login.body()).path("data").path("token").asString();
            }
            int status = user.isEmpty() ? 401 : 403;
            int code = user.isEmpty() ? 10002 : 10003;
            assertRetired(http.get("/api/user/ai-config", token), status, code);
            // 无效请求体也先被安全层拒绝，不能触发旧参数绑定或配置写入。
            assertRetired(http.putJson("/api/user/ai-config", "{}", token), status, code);
            assertRetired(http.delete("/api/user/ai-config/api-key", token), status, code);
            assertRetired(http.postJson("/api/user/ai-config/test", "{}", token, Map.of()), status, code);
        }
    }

    private void assertRetired(TestHttp.Resp response, int status, int code) throws Exception {
        assertThat(response.status()).as(response.body()).isEqualTo(status);
        assertThat(json.readTree(response.body()).path("code").asInt()).isEqualTo(code);
    }
}
