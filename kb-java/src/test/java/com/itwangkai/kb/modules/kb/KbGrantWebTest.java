package com.itwangkai.kb.modules.kb;

import com.itwangkai.kb.security.TestHttp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 知识库授权接口的 HTTP 契约测试（文档 §3.4）。
 *
 * <p>走真实容器 + 真实过滤器链 + 真实 JWT，只把数据库换成 H2（{@code kbdemo} profile）。
 *
 * <p><b>和 {@code KbCrudWebTest} 最大的不同：每个用例前重置 {@code kb_grant}。</b>
 * 授权是跨用例互相影响的 —— 给 9004 挂一条 DEPT 1000 的授权，会让 admin 从"读不到"
 * 变成"读得到"，后面任何断言 admin 读不到 9004 的用例都会假红。
 * CRUD 那边靠"只动自己造的数据"避开了，授权这边避不开：要验"授权生效 /
 * 取消后立即失效"，就得动种子库上的授权。重置脚本见
 * {@code src/test/resources/sql/reset-kb-grant.sql}。
 *
 * <p>断言一律落在具体字段上（HTTP 状态 + 业务码 + 具体 id），不匹配整段响应文本。
 *
 * <p><b>种子事实</b>（见 schema-kbdemo.sql，后面每个用例都靠它）：
 * <ul>
 *   <li>部门：1000 总公司 ├ 1001 研发部 ├ 1003 前端组；└ 1002 人力资源部</li>
 *   <li>用户：1 admin(1000, KB_ADMIN)、2 zhangsan(1001)、3 lisi(1002)、4 wangwu(1003)</li>
 *   <li>知识库：9001 INTERNAL(owner lisi)、9002 PRIVATE(owner zhangsan)、
 *       9003 PRIVATE(owner lisi)、9004 PRIVATE(owner lisi，已授 DEPT 1000 READ)</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@Sql(scripts = "classpath:sql/reset-kb-grant.sql",
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
@DisplayName("知识库授权：批量授权、名单查询、取消授权")
class KbGrantWebTest {

    private static final String PASSWORD = "admin123456";

    private static final long KB_INTERNAL = 9001L;
    private static final long KB_RD_PRIVATE = 9002L;
    private static final long KB_HR_PRIVATE = 9003L;
    private static final long KB_DEPT_GRANTED = 9004L;

    /** 种子里那条授权的 ID：9004 → DEPT 1000 READ */
    private static final long GRANT_SEED = 9501L;

    private static final long DEPT_ROOT = 1000L;
    private static final long DEPT_RD = 1001L;
    private static final long DEPT_HR = 1002L;
    private static final long DEPT_FE = 1003L;

    private static final long USER_ADMIN = 1L;
    private static final long USER_ZHANGSAN = 2L;
    private static final long USER_LISI = 3L;

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcTemplate jdbc;

    private TestHttp http;
    private String admin;
    private String zhangsan;
    private String lisi;

    @BeforeEach
    void setUp() throws Exception {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        admin = login("admin");
        zhangsan = login("zhangsan");
        lisi = login("lisi");
    }

    // ==================================================================
    // 1) 认证层：三个接口都要求登录
    // ==================================================================

    @Test
    @DisplayName("未登录批量授权 → 401 / 10002，且不落库")
    void anonymousAuthorizeIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ")), Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
        assertThat(countGrants(KB_HR_PRIVATE)).as("越权请求不该产生授权").isZero();
    }

    @Test
    @DisplayName("未登录查授权名单 → 401 / 10002")
    void anonymousListIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_DEPT_GRANTED + "/authorize");
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("未登录取消授权 → 401 / 10002，且种子那条还在")
    void anonymousRevokeIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.delete("/api/kb/" + KB_DEPT_GRANTED + "/authorize/" + GRANT_SEED, null);
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
        assertThat(activeGrants(KB_DEPT_GRANTED)).as("越权请求不该改数据").isEqualTo(1);
    }

    // ==================================================================
    // 2) 库不存在 → 10004（先判存在，再判权限）
    // ==================================================================

    @Test
    @DisplayName("给不存在的库授权 → 404 / 10004（不是 10003）")
    void authorizeOnMissingKbIsNotFound() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/99999999/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ")), lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    @Test
    @DisplayName("查不存在库的授权名单 → 404 / 10004")
    void listOnMissingKbIsNotFound() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/99999999/authorize", lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    @Test
    @DisplayName("取消不存在库的授权 → 404 / 10004")
    void revokeOnMissingKbIsNotFound() throws Exception {
        TestHttp.Resp r = http.delete("/api/kb/99999999/authorize/" + GRANT_SEED, lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    // ==================================================================
    // 3) 权限边界：批量授权与取消授权都要该库 MANAGE
    // ==================================================================

    @Test
    @DisplayName("对别人的 PRIVATE 库授权 → 403 / 10003（admin 也不是例外）")
    void authorizeRequiresManage() throws Exception {
        // 9002 是 zhangsan 的 PRIVATE 库，admin 既不是 owner 也没有授权
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_RD_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_HR, "READ")), admin, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(countGrants(KB_RD_PRIVATE)).as("被拒的请求不该落库").isZero();
    }

    @Test
    @DisplayName("INTERNAL 只给 READ：admin 能读 9001，但改不动它的授权")
    void internalReadDoesNotAllowAuthorize() throws Exception {
        assertThat(http.get("/api/kb/" + KB_INTERNAL, admin).status()).as("INTERNAL 应当可读").isEqualTo(200);

        TestHttp.Resp r = http.postJson("/api/kb/" + KB_INTERNAL + "/authorize",
                bodyOf(grant("DEPT", DEPT_HR, "READ")), admin, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(countGrants(KB_INTERNAL)).isZero();
    }

    @Test
    @DisplayName("取消授权同样要 MANAGE → 403 / 10003，且不改数据")
    void revokeRequiresManage() throws Exception {
        TestHttp.Resp r = http.delete("/api/kb/" + KB_DEPT_GRANTED + "/authorize/" + GRANT_SEED, admin);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(activeGrants(KB_DEPT_GRANTED)).as("被拒的请求不该改数据").isEqualTo(1);
    }

    // ==================================================================
    // 4) 查名单只要 READ（文档 §3.4.2）
    // ==================================================================

    @Test
    @DisplayName("靠部门授权拿到 READ 的人能看名单（admin 看 9004）")
    void readPermissionCanList() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_DEPT_GRANTED + "/authorize", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"grantId\":\"" + GRANT_SEED + "\"");
    }

    @Test
    @DisplayName("连 READ 都没有的人看不了名单 → 403 / 10003")
    void noReadCannotList() throws Exception {
        // 9003 是 lisi 的私有库，zhangsan 无任何授权
        TestHttp.Resp r = http.get("/api/kb/" + KB_HR_PRIVATE + "/authorize", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
    }

    // ==================================================================
    // 5) 批量授权：成功路径与字段回填
    // ==================================================================

    @Test
    @DisplayName("owner 给部门授权 → 200，successCount=1，failedItems 为空数组")
    void authorizeDeptSucceeds() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ")), lisi, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":1");
        assertThat(r.body()).contains("\"failedItems\":[]");
        assertThat(activeGrants(KB_HR_PRIVATE)).isEqualTo(1);
        assertThat(queryOne("SELECT perm_level FROM kb_grant WHERE kb_id = ? AND deleted = 0", KB_HR_PRIVATE))
                .isEqualTo("READ");
    }

    @Test
    @DisplayName("授权后立刻生效：zhangsan(研发部) 从此能读 9003")
    void grantTakesEffectImmediately() throws Exception {
        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, zhangsan).status())
                .as("授权前应当读不到").isEqualTo(403);

        http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ")), lisi, Map.of());

        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, zhangsan).status())
                .as("授权后应当立刻能读，无缓存").isEqualTo(200);
    }

    @Test
    @DisplayName("授给用户：谁被授权谁就能读，别人不受影响")
    void authorizeUserSucceeds() throws Exception {
        http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("USER", USER_ZHANGSAN, "READ")), lisi, Map.of());

        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, zhangsan).status()).isEqualTo(200);
        // wangwu 在另一个部门，不该因为别人被授权而拿到权限
        String wangwu = login("wangwu");
        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, wangwu).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("includeSubDept 不传时默认 true：祖先部门授权覆盖子部门的人")
    void includeSubDeptDefaultsToTrue() throws Exception {
        http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_ROOT, "READ")), lisi, Map.of());

        assertThat(queryOne("SELECT include_sub_dept FROM kb_grant WHERE kb_id = ? AND deleted = 0",
                KB_HR_PRIVATE)).as("默认应当落成 1").isEqualTo("1");
        // zhangsan 在 1001，是 1000 的严格后代
        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, zhangsan).status())
                .as("含子部门时应当可读").isEqualTo(200);
    }

    @Test
    @DisplayName("includeSubDept=false：本部门的人可读，子部门的人读不到")
    void includeSubDeptFalseExcludesDescendants() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                "{\"grants\":[" + grant("DEPT", DEPT_ROOT, "READ") + "],\"includeSubDept\":false}",
                lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);

        assertThat(queryOne("SELECT include_sub_dept FROM kb_grant WHERE kb_id = ? AND deleted = 0",
                KB_HR_PRIVATE)).isEqualTo("0");
        // admin 就在 1000，命中"授权主体正好是自己部门"
        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, admin).status())
                .as("本部门应当可读").isEqualTo(200);
        // zhangsan 在 1001，是后代，不该被覆盖
        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, zhangsan).status())
                .as("子部门不该被覆盖").isEqualTo(403);
    }

    @Test
    @DisplayName("用户授权行的 include_sub_dept 恒为 1，即使请求里传 false")
    void userGrantForcesIncludeSubDept() throws Exception {
        http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                "{\"grants\":[" + grant("USER", USER_ZHANGSAN, "READ") + "],\"includeSubDept\":false}",
                lisi, Map.of());

        // include_sub_dept 是 DEPT 专有的概念。USER 行上留一个 0，
        // 会让后来读库的人以为它有什么含义 —— 所以强制写 1。
        assertThat(queryOne("SELECT include_sub_dept FROM kb_grant WHERE kb_id = ? AND deleted = 0",
                KB_HR_PRIVATE)).isEqualTo("1");
    }

    @Test
    @DisplayName("一次可以授多条，全部成功")
    void authorizeMultipleSucceeds() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ") + "," + grant("USER", USER_ADMIN, "MANAGE")),
                lisi, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":2");
        assertThat(activeGrants(KB_HR_PRIVATE)).isEqualTo(2);
    }

    // ==================================================================
    // 6) 重复与逐条失败：整体 200，失败项进 failedItems
    // ==================================================================

    @Test
    @DisplayName("已存在的主体再授一次 → 20003，且不改动原那条")
    void duplicateReturns20003() throws Exception {
        // 9501 已经把 9004 授给 DEPT 1000 READ，这次换 WRITE —— 仍然算"该主体已授权"
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_DEPT_GRANTED + "/authorize",
                bodyOf(grant("DEPT", DEPT_ROOT, "WRITE")), lisi, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":0");
        assertThat(r.body()).contains("\"code\":20003");
        assertThat(activeGrants(KB_DEPT_GRANTED)).as("不该多出一行").isEqualTo(1);
        assertThat(queryOne("SELECT perm_level FROM kb_grant WHERE id = ?", GRANT_SEED))
                .as("原那条的级别不该被改掉").isEqualTo("READ");
    }

    @Test
    @DisplayName("同一批里自己重复 → 第一条成功，第二条 20003")
    void duplicateWithinSameBatch() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ") + "," + grant("DEPT", DEPT_RD, "READ")),
                lisi, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":1");
        assertThat(r.body()).contains("\"code\":20003");
        assertThat(activeGrants(KB_HR_PRIVATE)).isEqualTo(1);
    }

    @Test
    @DisplayName("部分成功：一条成功、一条主体不存在 → successCount=1 且 failedItems 有 20004")
    void partialSuccessIsNotAnError() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ") + "," + grant("DEPT", "9999", "READ")),
                lisi, Map.of());

        assertThat(r.status()).as("有业务原因失败也是整体 200").isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":1");
        assertThat(r.body()).contains("\"code\":20004");
        assertThat(r.body()).contains("\"subjectId\":\"9999\"");
        assertThat(activeGrants(KB_HR_PRIVATE)).as("成功的那条应当落库").isEqualTo(1);
    }

    @Test
    @DisplayName("部门不存在 → 20004")
    void deptNotFound() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", "9999", "READ")), lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":0");
        assertThat(r.body()).contains("\"code\":20004");
    }

    @Test
    @DisplayName("用户不存在 → 20004")
    void userNotFound() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("USER", "9999", "READ")), lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":0");
        assertThat(r.body()).contains("\"code\":20004");
    }

    @Test
    @DisplayName("subjectId 不是数字 → 逐条 10001，但整体仍是 200（不是 400）")
    void badSubjectIdIsPerItemFailure() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", "abc", "READ")), lisi, Map.of());

        // 这一条很关键：同样是 10001，这里的 HTTP 是 200。
        // 因为它不是"请求体格式不对"，而是"这一条内容不对"，其余条目还能继续处理。
        assertThat(r.status()).as("逐条参数错不该把整批打成 400").isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":0");
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(r.body()).contains("\"subjectId\":\"abc\"");
    }

    @Test
    @DisplayName("permLevel 非法 → 400 / 10001（整个请求被拒，不逐条）")
    void badPermLevelRejectsWholeRequest() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "ADMIN")), lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(activeGrants(KB_HR_PRIVATE)).isZero();
    }

    @Test
    @DisplayName("subjectType 非法 → 400 / 10001")
    void badSubjectTypeRejectsWholeRequest() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("GROUP", DEPT_RD, "READ")), lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("grants 为空 → 400 / 10001（没有\"一键清空\"这个操作）")
    void emptyGrantsIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                "{\"grants\":[]}", lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("grants 超过 200 条 → 400 / 10001")
    void tooManyGrantsIsRejected() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 201; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"subjectType\":\"DEPT\",\"subjectId\":\"1001\",\"permLevel\":\"READ\"}");
        }
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                "{\"grants\":[" + sb + "]}", lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("grants[].subjectId 为空串 → 400 / 10001")
    void blankSubjectIdIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", "", "READ")), lisi, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    // ==================================================================
    // 7) replace 全量覆盖
    // ==================================================================

    @Test
    @DisplayName("replace=true：旧授权被作废，新的一批生效（不是 20003）")
    void replaceOverwrites() throws Exception {
        // 先造一条旧的（DEPT 1001 READ），让 zhangsan 能读
        http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ")), lisi, Map.of());
        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, zhangsan).status()).isEqualTo(200);

        // 整批覆盖成"只有前端组(1003)的人能看"
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                "{\"grants\":[" + grant("DEPT", DEPT_FE, "READ") + "],\"replace\":true}",
                lisi, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":1");
        assertThat(r.body()).doesNotContain("20003");

        assertThat(activeGrants(KB_HR_PRIVATE)).as("只剩新的一条").isEqualTo(1);
        assertThat(queryOne("SELECT COUNT(*) FROM kb_grant WHERE kb_id = ? AND deleted = 1",
                KB_HR_PRIVATE)).as("旧那条是逻辑删除，行还在").isEqualTo("1");

        // 用 wangwu 来验"新授权生效"而不是用 lisi —— lisi 是 owner，
        // 他本来就读得到，拿他来断言等于什么都没验。
        String wangwu = login("wangwu");
        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, wangwu).status())
                .as("新授权应当立刻生效").isEqualTo(200);
        assertThat(http.get("/api/kb/" + KB_HR_PRIVATE, zhangsan).status())
                .as("被覆盖掉的授权应当立刻失效").isEqualTo(403);
    }

    @Test
    @DisplayName("replace=true 且本批全是旧主体 → 照样成功（因为先清后写）")
    void replaceReAllowsSameSubject() throws Exception {
        // 先给 9004 再挂一条 DEPT 1001，然后整批覆盖写回 DEPT 1000（种子那条的主体）
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_DEPT_GRANTED + "/authorize",
                "{\"grants\":[" + grant("DEPT", DEPT_ROOT, "MANAGE") + "],\"replace\":true}",
                lisi, Map.of());

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":1");
        assertThat(activeGrants(KB_DEPT_GRANTED)).isEqualTo(1);
        assertThat(queryOne("SELECT perm_level FROM kb_grant WHERE kb_id = ? AND deleted = 0",
                KB_DEPT_GRANTED)).as("级别应当被换掉").isEqualTo("MANAGE");
    }

    // ==================================================================
    // 8) 取消授权
    // ==================================================================

    @Test
    @DisplayName("取消授权后立刻失效（无缓存）")
    void revokeTakesEffectImmediately() throws Exception {
        assertThat(http.get("/api/kb/" + KB_DEPT_GRANTED, admin).status()).isEqualTo(200);

        TestHttp.Resp r = http.delete("/api/kb/" + KB_DEPT_GRANTED + "/authorize/" + GRANT_SEED, lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");

        assertThat(http.get("/api/kb/" + KB_DEPT_GRANTED, admin).status())
                .as("取消后应当立刻读不到").isEqualTo(403);
        assertThat(activeGrants(KB_DEPT_GRANTED)).isZero();
        assertThat(queryOne("SELECT COUNT(*) FROM kb_grant WHERE id = ? AND deleted = 1", GRANT_SEED))
                .as("是逻辑删除，行还留着").isEqualTo("1");
    }

    @Test
    @DisplayName("用 A 库的路径删 B 库的授权 → 404 / 10004，且 B 库那条完好")
    void revokeCrossKbIsRejected() throws Exception {
        // lisi 能管 9003，但 9501 属于 9004 —— 不能借道 9003 把它删掉
        TestHttp.Resp r = http.delete("/api/kb/" + KB_HR_PRIVATE + "/authorize/" + GRANT_SEED, lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
        assertThat(activeGrants(KB_DEPT_GRANTED)).as("9004 那条不该被动").isEqualTo(1);
    }

    @Test
    @DisplayName("重复取消同一条 → 第二次 404 / 10004")
    void revokeTwiceIsNotFound() throws Exception {
        assertThat(http.delete("/api/kb/" + KB_DEPT_GRANTED + "/authorize/" + GRANT_SEED, lisi).status())
                .isEqualTo(200);
        TestHttp.Resp r = http.delete("/api/kb/" + KB_DEPT_GRANTED + "/authorize/" + GRANT_SEED, lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    @Test
    @DisplayName("grantId 不是数字 → 400 / 10001")
    void revokeBadGrantId() throws Exception {
        TestHttp.Resp r = http.delete("/api/kb/" + KB_DEPT_GRANTED + "/authorize/abc", lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    // ==================================================================
    // 9) 名单查询：字段回填、过滤、分页
    // ==================================================================

    @Test
    @DisplayName("名单字段齐全：subjectName 与 grantedByName 都填好了")
    void listFillsNames() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_DEPT_GRANTED + "/authorize", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"grantId\":\"" + GRANT_SEED + "\"");
        assertThat(r.body()).contains("\"subjectType\":\"DEPT\"");
        assertThat(r.body()).contains("\"subjectId\":\"" + DEPT_ROOT + "\"");
        assertThat(r.body()).contains("\"subjectName\":\"总公司\"");
        assertThat(r.body()).contains("\"permLevel\":\"READ\"");
        assertThat(r.body()).contains("\"includeSubDept\":true");
        // granted_by = 3，昵称是"李四"
        assertThat(r.body()).contains("\"grantedByName\":\"李四\"");
        assertThat(r.body()).contains("\"grantedAt\":");
    }

    @Test
    @DisplayName("用户主体的 subjectName 是昵称，不是 ID")
    void listShowsUserNickname() throws Exception {
        http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("USER", USER_ZHANGSAN, "WRITE")), lisi, Map.of());

        TestHttp.Resp r = http.get("/api/kb/" + KB_HR_PRIVATE + "/authorize", lisi);
        assertThat(r.body()).contains("\"subjectName\":\"张三\"");
        assertThat(r.body()).contains("\"permLevel\":\"WRITE\"");
    }

    @Test
    @DisplayName("subjectType 过滤生效；空串表示不过滤")
    void listFiltersBySubjectType() throws Exception {
        http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ") + "," + grant("USER", USER_ADMIN, "MANAGE")),
                lisi, Map.of());

        TestHttp.Resp onlyUser = http.get("/api/kb/" + KB_HR_PRIVATE + "/authorize?subjectType=USER", lisi);
        assertThat(onlyUser.body()).contains("\"total\":1");
        assertThat(onlyUser.body()).contains("\"subjectType\":\"USER\"");
        assertThat(onlyUser.body()).doesNotContain("\"subjectType\":\"DEPT\"");

        TestHttp.Resp blank = http.get("/api/kb/" + KB_HR_PRIVATE + "/authorize?subjectType=", lisi);
        assertThat(blank.status()).as("空串应当被当成不过滤，而不是格式错误").isEqualTo(200);
        assertThat(blank.body()).contains("\"total\":2");
    }

    @Test
    @DisplayName("名单分页：total 正确、两页不重不漏")
    void listPaginates() throws Exception {
        http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ")
                        + "," + grant("USER", USER_ADMIN, "READ")
                        + "," + grant("USER", USER_LISI, "READ")),
                lisi, Map.of());

        TestHttp.Resp p1 = http.get("/api/kb/" + KB_HR_PRIVATE + "/authorize?pageNum=1&pageSize=2", lisi);
        TestHttp.Resp p2 = http.get("/api/kb/" + KB_HR_PRIVATE + "/authorize?pageNum=2&pageSize=2", lisi);

        assertThat(p1.body()).contains("\"total\":3");
        assertThat(p1.body()).contains("\"pageNum\":1");
        assertThat(p1.body()).contains("\"pageSize\":2");
        assertThat(p2.body()).contains("\"pageNum\":2");
        assertThat(grantsIn(p1.body())).hasSize(2);
        assertThat(grantsIn(p2.body())).hasSize(1);
        // 两页的 grantId 不能有交集
        assertThat(grantsIn(p1.body())).doesNotContainAnyElementsOf(grantsIn(p2.body()));
    }

    @Test
    @DisplayName("空名单返回 total=0 与空数组，不是 null")
    void listEmptyKb() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_HR_PRIVATE + "/authorize", lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"total\":0");
        assertThat(r.body()).contains("\"list\":[]");
    }

    @Test
    @DisplayName("名单 pageSize 超上限 → 400 / 10001")
    void listPageSizeTooLarge() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_DEPT_GRANTED + "/authorize?pageSize=101", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("名单 subjectType 非法 → 400 / 10001")
    void listBadSubjectType() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_DEPT_GRANTED + "/authorize?subjectType=GROUP", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    // ==================================================================
    // 10) 幂等键：收下但不生效
    // ==================================================================

    @Test
    @DisplayName("带 Idempotency-Key 重复提交同一批：第二次全是 20003（说明它没生效）")
    void idempotencyKeyIsNotEnforced() throws Exception {
        String body = bodyOf(grant("DEPT", DEPT_RD, "READ"));

        TestHttp.Resp first = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                body, lisi, Map.of("Idempotency-Key", "verify-key-0001"));
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        assertThat(first.body()).contains("\"successCount\":1");

        TestHttp.Resp second = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                body, lisi, Map.of("Idempotency-Key", "verify-key-0001"));
        assertThat(second.body()).contains("\"successCount\":0");
        assertThat(second.body()).contains("\"code\":20003");
        assertThat(activeGrants(KB_HR_PRIVATE)).as("没有因为幂等键而多出一行").isEqualTo(1);
    }

    @Test
    @DisplayName("Idempotency-Key 值不在白名单（含空格/尖括号/超长）也不影响接口")
    void idempotencyKeyWithIllegalCharsStillWorks() throws Exception {
        // 说明一下为什么这里不测"带换行的 key"：JDK 的 HttpClient 在**客户端**
        // 就会拒绝 `invalid header value`，那种值根本发不到服务端 —— 这本身是一层保护。
        // 所以服务端白名单要处理的是"能通过 HTTP 但形状可疑"的值，下面两个就是。
        TestHttp.Resp r = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_RD, "READ")), lisi,
                Map.of("Idempotency-Key", "abc def <<>>"));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"successCount\":1");

        TestHttp.Resp longKey = http.postJson("/api/kb/" + KB_HR_PRIVATE + "/authorize",
                bodyOf(grant("DEPT", DEPT_HR, "READ")), lisi,
                Map.of("Idempotency-Key", "k".repeat(200)));
        assertThat(longKey.status()).as(longKey.body()).isEqualTo(200);
        assertThat(longKey.body()).contains("\"successCount\":1");
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private String login(String username) throws Exception {
        TestHttp.Resp r = http.postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(r.status()).as("登录失败 " + username + "：" + r.body()).isEqualTo(200);
        return value(r, "token");
    }

    /** 拼一条授权项 */
    private static String grant(String subjectType, Object subjectId, String permLevel) {
        return "{\"subjectType\":\"" + subjectType + "\",\"subjectId\":\"" + subjectId
                + "\",\"permLevel\":\"" + permLevel + "\"}";
    }

    /** 拼一个只带 grants 的请求体（includeSubDept / replace 都不传，走默认值） */
    private static String bodyOf(String grantsJson) {
        return "{\"grants\":[" + grantsJson + "]}";
    }

    /**
     * 取响应体里第一个 {@code "key":"value"} 的 value。刻意不注入 ObjectMapper：
     * Boot 4 带的是 Jackson 3，为几个断言引它不值当，也与 TestHttp 的既定风格一致。
     */
    private static String value(TestHttp.Resp r, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(r.body());
        assertThat(m.find()).as("响应里没有 " + key + "：" + r.body()).isTrue();
        return m.group(1);
    }

    /** 取列表里所有 {@code "grantId":"..."} 的值，用于验证分页不重不漏 */
    private static java.util.List<String> grantsIn(String body) {
        Matcher m = Pattern.compile("\"grantId\"\\s*:\\s*\"(\\d+)\"").matcher(body);
        java.util.List<String> ids = new java.util.ArrayList<>();
        while (m.find()) {
            ids.add(m.group(1));
        }
        return ids;
    }

    /** 某库当前有效的授权条数 */
    private int activeGrants(long kbId) {
        return countOne("SELECT COUNT(*) FROM kb_grant WHERE kb_id = ? AND deleted = 0", kbId);
    }

    /** 某库全部授权条数（含已作废的） */
    private int countGrants(long kbId) {
        return countOne("SELECT COUNT(*) FROM kb_grant WHERE kb_id = ?", kbId);
    }

    private int countOne(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private String queryOne(String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }
}
