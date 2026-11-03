package com.itwangkai.kb.modules.aiconfig;

import com.itwangkai.kb.security.TestHttp;
import com.itwangkai.kb.config.properties.AiProperties;
import com.itwangkai.kb.modules.aiconfig.policy.AiEndpointPolicy;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Import;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import com.itwangkai.kb.support.StubHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 管理员平台配置：真实 JWT、HTTP、H2 和本地模型列表桩。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Import(PlatformAiConfigWebTest.FixtureEndpointConfig.class)
@DisplayName("/api/admin/ai-config：归属、凭据回显、不落明文、测试连接")
class PlatformAiConfigWebTest {

    // 只在本测试上下文批准夹具地址，生产白名单不会放行任意本地端口。
    private static final Set<String> APPROVED_FIXTURES = ConcurrentHashMap.newKeySet();
    static {
        APPROVED_FIXTURES.addAll(List.of("https://api.zhangsan.example/v1", "https://api.x.example/v1",
                "https://api.x.example/v2", "https://api.y.example/v1", "https://saved.example/v1"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixtureEndpointConfig {
        @Bean @Primary
        AiEndpointPolicy fixtureEndpointPolicy(AiProperties properties) {
            return new AiEndpointPolicy(properties) {
                @Override public String normalizeAndValidate(String raw) {
                    AiProperties fixtures = new AiProperties();
                    fixtures.setAllowedModelBaseUrls(new ArrayList<>(APPROVED_FIXTURES));
                    return new AiEndpointPolicy(fixtures).normalizeAndValidate(raw);
                }
            };
        }
    }

    private static StubHttpServer fixtureStub(Function<StubHttpServer.Request, StubHttpServer.Answer> responder)
            throws java.io.IOException {
        StubHttpServer stub = StubHttpServer.start(responder);
        APPROVED_FIXTURES.add(stub.baseUrl());
        return stub;
    }


    private static final String PASSWORD = "admin123456";
    private static final String PATH = "/api/admin/ai-config";


    /** 一把形状正常的假 Key。够长（≥12）所以会走"留前 3 后 4"那条打码分支。 */
    private static final String KEY_A = "sk-zhangsan-aaaa-bbbb-3f2a";

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private com.itwangkai.kb.modules.aiconfig.crypto.ApiKeyCipher cipher;

    private TestHttp http;
    private String secondAdmin;
    private String admin;

    @BeforeEach
    void setUp() throws Exception {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        jdbc.update("INSERT INTO sys_user (id,username,password,nickname,dept_id,roles,status) SELECT 8871,'platform-admin',password,'平台管理员',dept_id,roles,status FROM sys_user WHERE id=1");
        secondAdmin = login("platform-admin");
        admin = login("admin");
        clearTable();
    }

    @AfterEach
    void tearDown() {
        // 自己造的数据自己清（本类都会造行），免得污染同一 JVM 里的其它测试
        clearTable();
        jdbc.update("DELETE FROM sys_user WHERE id=8871");
    }

    // ==================================================================
    // 一、认证、路由与归属
    // ==================================================================

    @Test
    @DisplayName("未登录 → 401 / 10002（安全层先于 MVC，读与写都一样）")
    void anonymousIsUnauthorized() throws Exception {
        assertCode(http.get(PATH), 401, 10002);
        assertCode(http.postJson(PATH + "/test", "{}", Map.of()), 401, 10002);
    }


    @Test
    @DisplayName("从未配置过 → 空态而不是 404（空态是正常态）")
    void emptyStateIsNotAnError() throws Exception {
        JsonNode data = data(http.get(PATH, admin));

        assertThat(text(data, "provider")).isNull();
        assertThat(text(data, "baseUrl")).isNull();
        assertThat(text(data, "chatModel")).isNull();
        assertThat(text(data, "apiKeyHint")).isNull();
        assertThat(data.path("hasApiKey").asBoolean()).isFalse();
        assertThat(text(data, "updatedAt")).isNull();
        assertThat(data.path("configured").asBoolean()).isFalse();
        assertThat(text(data, "source")).isEqualTo("deployment");
    }



    // ==================================================================
    // 二、凭据不许出明文
    // ==================================================================

    @Test
    @DisplayName("★ 响应体里不含刚存进去的明文 Key，只回打码值")
    void responseNeverCarriesThePlaintextKey() throws Exception {
        TestHttp.Resp saveResp = save(url("https://api.x.example/v1", KEY_A, "gpt-4o-mini"), admin);
        assertThat(saveResp.body()).as("保存接口自己也不该把 Key 回显出来").doesNotContain(KEY_A);

        TestHttp.Resp getResp = http.get(PATH, admin);
        assertThat(getResp.body()).as("读接口泄漏了明文 Key").doesNotContain(KEY_A);

        JsonNode data = data(getResp);
        assertThat(text(data, "apiKeyHint"))
                .as("打码值要能让用户认出'这是哪一把'，但不能拼出原文")
                .isEqualTo("sk-****3f2a");
        assertThat(data.path("hasApiKey").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("★ 库里存的是密文：不是明文、长度符合 IV(12)+密文+标签(16)、可 base64 解码")
    void storedValueIsCiphertextNotPlaintext() throws Exception {
        assertCode(save(url("https://api.x.example/v1", KEY_A, "m1"), admin), 200, 0);

        String stored = cipherOf();
        assertThat(stored)
                .as("库里的这一列就是明文 —— 加密完全没生效")
                .isNotEqualTo(KEY_A)
                .doesNotContain(KEY_A);
        assertThat(Base64.getDecoder().decode(stored))
                .as("长度对不上说明 IV / 标签有一处没按约定拼进去")
                .hasSize(12 + KEY_A.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 16);
    }



    @Test
    @DisplayName("清空 Key 保留地址与模型，且幂等（本来就没有也返回成功）")
    void clearApiKeyIsIdempotent() throws Exception {
        assertCode(save(url("https://api.x.example/v1", KEY_A, "m1"), admin), 200, 0);

        assertCode(http.delete(PATH + "/api-key", admin), 200, 0);

        JsonNode data = data(http.get(PATH, admin));
        assertThat(data.path("hasApiKey").asBoolean()).isFalse();
        assertThat(text(data, "apiKeyHint")).isNull();
        assertThat(cipherOf()).as("列没有被置 NULL").isNull();
        assertThat(text(data, "baseUrl"))
                .as("只清凭据，地址要留着 —— 否则用户下次还得重填地址")
                .isEqualTo("https://api.x.example/v1");
        assertThat(text(data, "chatModel")).isEqualTo("m1");

        // 再清一次：已经是空的了，仍然成功（不报 404/400，用户的意图已经达成）
        assertCode(http.delete(PATH + "/api-key", admin), 200, 0);
    }


    @Test
    @DisplayName("updatedAt 带时区偏移，能被 OffsetDateTime 解析（不带偏移前端会差 8 小时）")
    void updatedAtCarriesOffset() throws Exception {
        assertCode(save(url("https://api.x.example/v1", KEY_A, "m1"), admin), 200, 0);

        String updatedAt = text(data(http.get(PATH, admin)), "updatedAt");
        assertThat(updatedAt)
                .as("空值说明 updated_at 没被写进去")
                .isNotNull();
        assertThat(updatedAt).as("没有时区偏移，前端可能按 UTC 解析").containsPattern("[+-]\\d{2}:\\d{2}$");
        // 能解析出来才算数：匹配一个形如 +08:00 的后缀很容易，真正是合法时刻是另一件事
        assertThat(OffsetDateTime.parse(updatedAt)).isNotNull();
    }

    // ==================================================================
    // 三、参数校验
    // ==================================================================

    @Test
    @DisplayName("provider 形状非法 / baseUrl 不是 http(s) / 超长 → 一律 400 / 10001")
    void invalidFieldsAreRejected() throws Exception {
        assertCode(save("{\"provider\":\"Bad Provider!\",\"baseUrl\":\"https://a.example/v1\"}", admin),
                400, 10001);
        assertCode(save("{\"provider\":\"custom\",\"baseUrl\":\"ftp://a.example/v1\"}", admin),
                400, 10001);
        assertCode(save("{\"provider\":\"custom\"}", admin), 400, 10001);
        assertCode(save("{\"baseUrl\":\"https://a.example/v1\"}", admin), 400, 10001);
        assertCode(save("{\"provider\":\"custom\",\"baseUrl\":\"https://a.example/" + "x".repeat(300) + "\"}",
                admin), 400, 10001);
    }

    @Test
    @DisplayName("★ baseUrl 只剩 scheme（https:// 这类）→ 10001，而不是更深处的 URI 异常")
    void baseUrlWithoutHostIsRejected() throws Exception {
        // 它能过 @Pattern（https:// 后面跟着一个 /），规整时去完尾斜杠就只剩 scheme。
        // 不拦的话 URI.create 会在更深处抛一个与"你少填了主机名"毫无关系的异常。
        assertCode(save("{\"provider\":\"custom\",\"baseUrl\":\"https://\"}", admin), 400, 10001);
        assertCode(save("{\"provider\":\"custom\",\"baseUrl\":\"http://////\"}", admin), 400, 10001);
    }

    @Test
    @DisplayName("baseUrl 的尾斜杠被去掉（否则会拼成 //models，有些网关直接 404）")
    void trailingSlashesAreNormalized() throws Exception {
        assertCode(save("{\"provider\":\"custom\",\"baseUrl\":\"https://api.x.example/v1///\"}", admin), 200, 0);

        assertThat(text(data(http.get(PATH, admin)), "baseUrl")).isEqualTo("https://api.x.example/v1");
    }

    // ==================================================================
    // 四、测试连接（真起桩）
    // ==================================================================

    @Test
    @DisplayName("★ 先测再存：还没保存也能测，且把模型列表带回来（去重保序）")
    void probeWorksBeforeSaving() throws Exception {
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.json(
                "{\"data\":[{\"id\":\"b-model\"},{\"id\":\"a-model\"},{\"id\":\"b-model\"}]}"))) {

            TestHttp.Resp resp = http.postJson(PATH + "/test",
                    "{\"baseUrl\":\"" + stub.baseUrl() + "\",\"apiKey\":\"" + KEY_A + "\"}", admin, Map.of());

            assertCode(resp, 200, 0);
            JsonNode data = data(resp);
            assertThat(models(data))
                    .as("上游把同一个模型列了两遍，下拉框里出现重复项很扎眼")
                    .containsExactly("b-model", "a-model");
            assertThat(text(data, "message")).contains("取到 2 个");
            assertThat(text(data, "baseUrl")).isEqualTo(stub.baseUrl());
            assertThat(data.path("latencyMs").asLong()).isGreaterThanOrEqualTo(0L);

            // 凭据确实发到了上游，而且是规范的那一种写法
            assertThat(stub.lastRequest().path()).isEqualTo("/models");
            assertThat(stub.lastRequest().method()).isEqualTo("GET");
            assertThat(stub.lastRequest().header("Authorization")).isEqualTo("Bearer " + KEY_A);
        }
        // 而且这一路没有落库：先测再存的意义就是不把可能是错的 Key 存下来
        assertThat(configuredRowIds()).isEmpty();
    }

    @Test
    @DisplayName("★ 不带请求体直接测 → 用库里已保存的那份；密文解出来就是原文")
    void probeFallsBackToSavedConfig() throws Exception {
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.json(
                "{\"data\":[{\"id\":\"deepseek-chat\"}]}"))) {
            assertCode(save(url(stub.baseUrl(), KEY_A, "deepseek-chat"), admin), 200, 0);

            // 空 body（Content-Length: 0）→ Spring 对 @RequestBody(required=false) 传的就是 null，
            // 控制器里那句 `req == null ? new AiConfigTestReq() : req` 就是为它准备的。
            // 少了那句这里会 500。
            TestHttp.Resp resp = http.postJson(PATH + "/test", "", admin, Map.of());

            assertCode(resp, 200, 0);
            assertThat(models(data(resp))).containsExactly("deepseek-chat");
            assertThat(stub.lastRequest().header("Authorization"))
                    .as("存的是密文，发出去的必须是最初那把明文 —— 解密链断了")
                    .isEqualTo("Bearer " + KEY_A);
        }
    }


    @Test
    @DisplayName("★ 回落是逐字段的：请求体给的 Key + 库里存的地址，要能拼起来用")
    void fallbackIsPerField() throws Exception {
        // 用户改完 provider、地址早就存好了，只想拿一把新 Key 试一下。这时前端不该
        // （也无法）把地址再拼一遍，"只补 Key、地址沿用库里那份"是必须成立的组合。
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.json(
                "{\"data\":[{\"id\":\"m-from-stub\"}]}"))) {
            assertCode(save("{\"provider\":\"custom\",\"baseUrl\":\"" + stub.baseUrl() + "\"}", admin), 200, 0);

            TestHttp.Resp resp = http.postJson(PATH + "/test",
                    "{\"apiKey\":\"" + KEY_A + "\"}", admin, Map.of());

            assertCode(resp, 200, 0);
            assertThat(models(data(resp))).containsExactly("m-from-stub");
            assertThat(stub.lastRequest().header("Authorization")).isEqualTo("Bearer " + KEY_A);
        }
    }

    @Test
    @DisplayName("★ 上游 401 且原文回显了 Key → 40004，且转给用户的文案里不会有完整明文")
    void upstreamRejectionIsSanitized() throws Exception {
        // OpenAI 的经典文案就是这种形状：把 Key 的前缀后缀带回来。
        String upstream = "{\"error\":{\"message\":\"Incorrect API key provided: " + KEY_A
                + ". You can find your API key at ...\"}}";
        try (StubHttpServer stub = fixtureStub(
                request -> new StubHttpServer.Answer(401, "application/json;charset=UTF-8", upstream, 0L))) {

            TestHttp.Resp resp = http.postJson(PATH + "/test",
                    "{\"baseUrl\":\"" + stub.baseUrl() + "\",\"apiKey\":\"" + KEY_A + "\"}", admin, Map.of());

            assertCode(resp, 200, 40004);
            assertThat(resp.body())
                    .as("上游的原文里带着完整 Key，直接转出去等于把它抄进了前端日志和截图")
                    .doesNotContain(KEY_A);
            assertThat(resp.body()).as("该保留的信息（哪把 Key 被拒）还是要留着").contains("sk-****3f2a");
        }
    }

    @Test
    @DisplayName("上游没有 /models 端点（404/405）→ 40005，且不跟重定向")
    void missingModelListEndpointIsDistinctFromBadCredential() throws Exception {
        // 这条码是刻意与 40004 分开的：404 说明"地址不对"，用户该去改 baseUrl；
        // 都归到"凭据无效"会让他去换一把本来没问题的 Key。
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.status(404))) {
            assertCode(probeStub(stub, admin), 200, 40005);
        }
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.status(405))) {
            assertCode(probeStub(stub, admin), 200, 40005);
        }
        // 3xx 也走这条：不跟随重定向（跟随会把 Authorization 头带到另一个主机上）
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.status(302))) {
            TestHttp.Resp resp = probeStub(stub, admin);
            assertCode(resp, 200, 40005);
            assertThat(resp.body()).contains("跳转");
        }
    }

    @Test
    @DisplayName("上游 5xx / 429 → 40002（服务暂不可用），文案里带原始状态码")
    void upstreamErrorsBecomeUnavailable() throws Exception {
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.status(500))) {
            TestHttp.Resp resp = probeStub(stub, admin);
            assertCode(resp, 200, 40002);
            assertThat(resp.body()).contains("500");
        }
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.status(429))) {
            assertCode(probeStub(stub, admin), 200, 40002);
        }
    }

    @Test
    @DisplayName("连不上（端口没人听）→ 40002，文案里点名主机与端口，不带 Key")
    void connectionRefusedBecomesUnavailable() throws Exception {
        // 起一个桩拿端口，立刻关掉 —— 这个端口此刻确定没人听
        String deadUrl;
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.json("{}"))) {
            deadUrl = stub.baseUrl();
        }

        TestHttp.Resp resp = http.postJson(PATH + "/test",
                "{\"baseUrl\":\"" + deadUrl + "\",\"apiKey\":\"" + KEY_A + "\"}", admin, Map.of());

        assertCode(resp, 200, 40002);
        assertThat(resp.body()).as("连不上的提示要给出主机与端口，否则用户无从下手").contains("127.0.0.1");
        assertThat(resp.body()).doesNotContain(KEY_A);
    }

    @Test
    @DisplayName("上游返回 200 但没有模型列表 → 算成功，只是清单为空（不能把能用的配置说成不能用）")
    void successfulProbeWithoutModelListStillSucceeds() throws Exception {
        // HTTP 200 已经证明凭据是对的。这时候因为解析不出模型名就报失败，
        // 会把一个可用的配置说成不可用 —— 用户会去换 Key，越换越远。
        try (StubHttpServer stub = fixtureStub(
                request -> StubHttpServer.Answer.json("{\"unexpected\":\"shape\"}"))) {

            TestHttp.Resp resp = probeStub(stub, admin);

            assertCode(resp, 200, 0);
            JsonNode data = data(resp);
            assertThat(models(data)).isEmpty();
            assertThat(text(data, "message")).contains("手动填写模型名");
        }
    }

    @Test
    @DisplayName("探测不修改平台配置：请求体里的地址不回写数据库")
    void probeDoesNotWriteAnything() throws Exception {
        try (StubHttpServer stub = fixtureStub(request -> StubHttpServer.Answer.json("{\"data\":[]}"))) {
            assertCode(save("{\"provider\":\"custom\",\"baseUrl\":\"https://saved.example/v1\","
                    + "\"apiKey\":\"" + KEY_A + "\"}", admin), 200, 0);

            assertCode(probeStub(stub, admin), 200, 0);
        }

        // "测试连接"是个只读动作：它带的地址只用于这一次请求
        assertThat(text(data(http.get(PATH, admin)), "baseUrl")).isEqualTo("https://saved.example/v1");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /** 一次"测试连接"，地址用桩的地址、凭据用请求体里那把 */
    private TestHttp.Resp probeStub(StubHttpServer stub, String token) throws Exception {
        return http.postJson(PATH + "/test",
                "{\"baseUrl\":\"" + stub.baseUrl() + "\",\"apiKey\":\"" + KEY_A + "\"}", token, Map.of());
    }

    private TestHttp.Resp save(String json, String token) throws Exception {
        var body = objectMapper.readTree(json);
        if (!body.has("chatModel")) ((tools.jackson.databind.node.ObjectNode) body).put("chatModel", "default-test-model");
        return http.putJson(PATH, objectMapper.writeValueAsString(body), token);
    }

    private static String url(String baseUrl, String apiKey, String chatModel) {
        return "{\"provider\":\"custom\",\"baseUrl\":\"" + baseUrl + "\","
                + "\"chatModel\":\"" + chatModel + "\",\"apiKey\":\"" + apiKey + "\"}";
    }

    private JsonNode data(TestHttp.Resp resp) throws Exception {
        assertThat(resp.status()).as(resp.body()).isEqualTo(200);
        JsonNode root = objectMapper.readTree(resp.body());
        assertThat(root.get("code").asInt()).as(resp.body()).isZero();
        return root.get("data");
    }

    private static void assertCode(TestHttp.Resp r, int status, int code) {
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        assertThat(r.body()).as(r.body()).contains("\"code\":" + code);
    }

    private static List<String> models(JsonNode data) {
        List<String> out = new ArrayList<>();
        for (JsonNode item : data.path("models")) {
            out.add(item.asText());
        }
        return out;
    }

    /** 取字段；null 与"字段不存在"都归一成 null（断言不必关心其中一种） */
    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNull() || value.isMissingNode() ? null : value.asText();
    }

    private List<Long> configuredRowIds() {
        return jdbc.queryForList("SELECT id FROM platform_ai_config WHERE provider IS NOT NULL", Long.class);
    }

    private String cipherOf() {
        return firstOrNull("SELECT api_key_cipher FROM platform_ai_config WHERE id = ?", 1L);
    }

    private String firstOrNull(String sql, Object... args) {
        List<String> rows = jdbc.queryForList(sql, String.class, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void clearTable() {
        jdbc.update("UPDATE platform_ai_config SET provider=NULL,base_url=NULL,chat_model=NULL,api_key_cipher=NULL,api_key_hint=NULL,updated_by=NULL WHERE id=1");
    }

    private String login(String username) throws Exception {
        TestHttp.Resp r = http.postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(r.status()).as("登录失败 " + username + "：" + r.body()).isEqualTo(200);
        return objectMapper.readTree(r.body()).get("data").get("token").asText();
    }
    @Test void employeeAndAnonymousManagementMatrix() throws Exception {
        String employee = login("zhangsan");
        for (String token : java.util.Arrays.asList(null, employee)) {
            int status = token == null ? 401 : 403;
            int code = token == null ? 10002 : 10003;
            assertCode(http.get(PATH, token), status, code);
            assertCode(http.putJson(PATH, url("https://api.x.example/v1", KEY_A, "m1"), token), status, code);
            assertCode(http.delete(PATH + "/api-key", token), status, code);
            assertCode(http.postJson(PATH + "/test", "{}", token, Map.of()), status, code);
        }
    }
    @Test void administratorsShareOneRowAndDoNotOwnItsKey() throws Exception {
        try (var stub = fixtureStub(r -> StubHttpServer.Answer.json("{}"))) {
            assertCode(save(url(stub.baseUrl(), KEY_A, "m1"), admin), 200, 0);
            String before = cipherOf();
            assertThat(text(data(http.get(PATH, secondAdmin)), "chatModel")).isEqualTo("m1");
            assertCode(save(url(stub.baseUrl() + "///", " ", "m2"), secondAdmin), 200, 0);
            assertThat(cipherOf()).isEqualTo(before);
            assertCode(http.postJson(PATH + "/test", "{}", secondAdmin, Map.of()), 200, 0);
            assertThat(stub.lastRequest().header("Authorization")).isEqualTo("Bearer " + KEY_A);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM platform_ai_config", Long.class)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT updated_by FROM platform_ai_config WHERE id=1", Long.class)).isEqualTo(8871L);
            assertCode(http.delete(PATH + "/api-key", secondAdmin), 200, 0);
            assertThat(data(http.get(PATH, admin)).path("hasApiKey").asBoolean()).isFalse();
        }
    }
    @Test void changingAddressNeverSendsOldKeyToNewEndpoint() throws Exception {
        try (var a = fixtureStub(r -> StubHttpServer.Answer.json("{}"));
             var b = fixtureStub(r -> StubHttpServer.Answer.json("{}"))) {
            assertCode(save(url(a.baseUrl(), KEY_A, "m1"), admin), 200, 0);
            String body = objectMapper.writeValueAsString(Map.of("baseUrl", b.baseUrl()));
            assertCode(http.postJson(PATH + "/test", body, secondAdmin, Map.of()), 200, 0);
            assertThat(b.lastRequest().header("Authorization")).isNull();
            assertThat(cipherOf()).isNotNull();
            assertCode(save(url(b.baseUrl(), "", "m2"), secondAdmin), 200, 0);
            assertThat(cipherOf()).isNull();
            assertCode(http.postJson(PATH + "/test", "{}", admin, Map.of()), 200, 0);
            assertThat(b.lastRequest().header("Authorization")).isNull();
        }
    }
    @Test void localKeylessModelCanBeTestedAndSaved() throws Exception {
        try (var stub = fixtureStub(r -> StubHttpServer.Answer.json("{\"data\":[{\"id\":\"local\"}]}"))) {
            String body = objectMapper.writeValueAsString(Map.of("baseUrl", stub.baseUrl()));
            assertCode(http.postJson(PATH + "/test", body, admin, Map.of()), 200, 0);
            assertThat(stub.lastRequest().header("Authorization")).isNull();
            assertCode(save(url(stub.baseUrl(), "", "local"), admin), 200, 0);
            JsonNode value = data(http.get(PATH, secondAdmin));
            assertThat(value.path("configured").asBoolean()).isTrue();
            assertThat(text(value, "source")).isEqualTo("platform");
            assertCode(http.postJson(PATH + "/test", "{}", admin, Map.of()), 200, 0);
            assertThat(stub.lastRequest().header("Authorization")).isNull();
        }
    }
    @Test void chatModelIsRequiredAndProbeWithoutAddressIsNotConfigured() throws Exception {
        assertCode(http.putJson(PATH, "{\"provider\":\"custom\",\"baseUrl\":\"https://api.x.example/v1\"}", admin), 400, 10001);
        assertCode(http.putJson(PATH, url("https://api.x.example/v1", "", " "), admin), 400, 10001);
        assertCode(http.postJson(PATH + "/test", "{}", admin, Map.of()), 200, 40006);
    }
    @Test void legacyEmployeeConfigurationDoesNotBecomePlatformConfiguration() throws Exception {
        jdbc.update("INSERT INTO user_ai_config (id,user_id,provider,base_url,chat_model,api_key_cipher) VALUES (8872,2,'custom','http://169.254.169.254/','old','AAAA')");
        try {
            assertThat(data(http.get(PATH, admin)).path("configured").asBoolean()).isFalse();
            assertCode(http.postJson(PATH + "/test", "{}", admin, Map.of()), 200, 40006);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_ai_config WHERE id=8872", Long.class)).isEqualTo(1L);
        } finally { jdbc.update("DELETE FROM user_ai_config WHERE id=8872"); }
    }
    @Test void parallelAdministratorsCannotLoseNewKeyDuringModelOnlySave() throws Exception {
        try (var stub = fixtureStub(r -> StubHttpServer.Answer.json("{}"));
             var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            assertCode(save(url(stub.baseUrl(), KEY_A, "m1"), admin), 200, 0);
            for (int i = 0; i < 8; i++) {
                String next = "sk-concurrent-key-" + i;
                var start = new java.util.concurrent.CountDownLatch(1);
                var a = executor.submit(() -> { start.await(); return save(url(stub.baseUrl(), next, "new-key"), admin); });
                var b = executor.submit(() -> { start.await(); return save(url(stub.baseUrl(), "", "new-model"), secondAdmin); });
                start.countDown();
                assertCode(a.get(10, java.util.concurrent.TimeUnit.SECONDS), 200, 0);
                assertCode(b.get(10, java.util.concurrent.TimeUnit.SECONDS), 200, 0);
                assertCode(http.postJson(PATH + "/test", "{}", admin, Map.of()), 200, 0);
                assertThat(stub.lastRequest().header("Authorization")).isEqualTo("Bearer " + next);
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM platform_ai_config", Long.class)).isEqualTo(1L);
        }
    }

    @Test void platformCipherCannotBeDecryptedAsEitherAdministratorOrEmployee() throws Exception {
        assertCode(save(url("https://api.x.example/v1", KEY_A, "m1"), admin), 200, 0);
        String encrypted = cipherOf();
        for (long userId : new long[] {1L, 2L, 8871L}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> cipher.decrypt(encrypted, userId))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(cipher.decrypt(encrypted, -1L)).isEqualTo(KEY_A);
    }

}
