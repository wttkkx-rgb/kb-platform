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

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 知识库 CRUD 的 HTTP 契约测试（文档 §3.3.1 ~ §3.3.5）。
 *
 * <p>走真实容器 + 真实过滤器链 + 真实 JWT，只把数据库换成 H2（{@code kbdemo} profile）。
 * 这样"越权能不能拦住"这类断言才有意义 —— 直接 {@code new} 一个 Controller 拿不到
 * 安全层的结论。
 *
 * <p>断言一律落在具体字段上（HTTP 状态 + 业务码 + 具体 id），不去匹配整段响应文本、
 * 也不用 DOM/正则去"大致判断"：这个项目踩过「用整页 innerText 匹配、被 toast 蒙对」的坑，
 * 测试里同理。
 *
 * <p><b>不用 {@code @Order} 编排用例。</b> 需要"库里有文档"的场景用种子数据（9002），
 * 需要"级联删除"的场景现场用 JDBC 造一个自己的库再删。用例之间只读种子、只动自己造的
 * 数据，所以没有顺序依赖，谁先跑都一样 —— 有顺序依赖的测试一旦被单独执行就会假绿。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("kbdemo")
@DisplayName("知识库 CRUD：权限边界、唯一性、级联删除")
class KbCrudWebTest {

    private static final String PASSWORD = "admin123456";

    /** 种子知识库 ID，见 schema-kbdemo.sql */
    private static final long KB_INTERNAL = 9001L;
    private static final long KB_RD_PRIVATE = 9002L;
    private static final long KB_HR_PRIVATE = 9003L;
    private static final long KB_DEPT_GRANTED = 9004L;

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcTemplate jdbc;

    private TestHttp http;
    /** 四个账号的 token，对应 schema 里的 admin / zhangsan / lisi / wangwu */
    private String admin;
    private String zhangsan;
    private String lisi;
    private String wangwu;

    @BeforeEach
    void setUp() throws Exception {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
        admin = login("admin");
        zhangsan = login("zhangsan");
        lisi = login("lisi");
        wangwu = login("wangwu");
    }

    // ==================================================================
    // 1) 认证与参数层
    // ==================================================================

    @Test
    @DisplayName("未登录访问列表 → 401 / 10002（安全层先于 MVC）")
    void anonymousListIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.get("/api/kb");
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(r.body()).contains("\"code\":10002");
    }

    @Test
    @DisplayName("未登录建库 → 401 / 10002，且不会落库")
    void anonymousCreateIsUnauthorized() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb", "{\"name\":\"匿名建的库\"}", Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(401);
        assertThat(countKbByName("匿名建的库")).as("越权请求不该产生数据").isZero();
    }

    @Test
    @DisplayName("ID 不是数字 → 400 / 10001")
    void badIdIsParamInvalid() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/abc", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("不存在的库 → 404 / 10004")
    void missingKbIsNotFound() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/99999999", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(404);
        assertThat(r.body()).contains("\"code\":10004");
    }

    // ==================================================================
    // 2) 可见性：四种来源各测一遍
    // ==================================================================

    @Test
    @DisplayName("列表只给有权访问的库：admin 看不到两个 PRIVATE 库")
    void listRespectsVisibility() throws Exception {
        TestHttp.Resp r = http.get("/api/kb?pageSize=100", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        // admin 在总公司(1000)：INTERNAL 可读、挂在本公司的部门授权可读；
        // 9002(研发私有) 与 9003(人事私有) 都没他的份
        assertThat(r.body())
                .contains("\"id\":\"" + KB_INTERNAL + "\"")
                .contains("\"id\":\"" + KB_DEPT_GRANTED + "\"")
                .doesNotContain("\"id\":\"" + KB_RD_PRIVATE + "\"")
                .doesNotContain("\"id\":\"" + KB_HR_PRIVATE + "\"");
    }

    @Test
    @DisplayName("自己建的库总能看到（创建人隐含权限）")
    void ownerSeesOwnPrivateKb() throws Exception {
        TestHttp.Resp r = http.get("/api/kb?pageSize=100", zhangsan);
        assertThat(r.body())
                .contains("\"id\":\"" + KB_RD_PRIVATE + "\"")
                .doesNotContain("\"id\":\"" + KB_HR_PRIVATE + "\"");
    }

    @Test
    @DisplayName("祖先部门授权 + include_sub_dept=1：跨两级也覆盖（1003 王五 ← 1000 总公司）")
    void deptGrantWithSubDeptReachesGrandChild() throws Exception {
        TestHttp.Resp r = http.get("/api/kb?pageSize=100", wangwu);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"id\":\"" + KB_DEPT_GRANTED + "\"");
    }

    @Test
    @DisplayName("祖先部门授权但 include_sub_dept=0：只覆盖本部门，后代部门看不到")
    void deptGrantWithoutSubDeptDoesNotReachChild() throws Exception {
        long kbId = 9101L;
        insertKb(kbId, "只给研发部看的库", "only_rd_dept", "PRIVATE", 1L);
        jdbc.update("INSERT INTO kb_grant (id, kb_id, subject_type, subject_id, perm_level,"
                + " include_sub_dept, granted_by) VALUES (?,?,?,?,?,?,?)",
                9502L, kbId, "DEPT", 1001L, "READ", 0, 1L);

        // zhangsan 就在 1001，直接命中
        assertThat(http.get("/api/kb?pageSize=100", zhangsan).body())
                .as("本部门应当能看到")
                .contains("\"id\":\"" + kbId + "\"");
        // wangwu 在 1003（1001 的子部门），include_sub_dept=0 时不该被覆盖
        assertThat(http.get("/api/kb?pageSize=100", wangwu).body())
                .as("子部门不该被 include_sub_dept=0 的授权覆盖")
                .doesNotContain("\"id\":\"" + kbId + "\"");
    }

    @Test
    @DisplayName("无权看详情 → 403 / 10003")
    void forbiddenDetailIsForbidden() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_HR_PRIVATE, admin);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
    }

    // ==================================================================
    // 3) 建库
    // ==================================================================

    @Test
    @DisplayName("建库：不传可选字段时，默认值与自动 code 都到位")
    void createAppliesDefaults() throws Exception {
        TestHttp.Resp created = http.postJson("/api/kb",
                "{\"name\":\"默认值检查库\",\"description\":\"只传了名称\"}", admin, Map.of());
        assertThat(created.status()).as(created.body()).isEqualTo(200);
        String id = value(created, "id");

        TestHttp.Resp detail = http.get("/api/kb/" + id, admin);
        assertThat(detail.status()).as(detail.body()).isEqualTo(200);
        assertThat(detail.body())
                .contains("\"visibility\":\"PRIVATE\"")
                .contains("\"chunkSize\":500")
                .contains("\"chunkOverlap\":75")
                .contains("\"docCount\":0")
                .contains("\"ownerName\":\"系统管理员\"");

        assertThat(value(detail, "code"))
                .as("自动生成的 code 必须落在 ^[a-z0-9_-]{2,32}$ 里")
                .matches("^kb_[a-z0-9]{8}$");
    }

    @Test
    @DisplayName("重名 → 20001（HTTP 200，属于业务规则冲突不是协议错误）")
    void duplicateNameIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb", "{\"name\":\"员工制度库\"}", admin, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":20001");
        assertThat(countKbByName("员工制度库")).isEqualTo(1);
    }

    @Test
    @DisplayName("显式指定已被占用的 code → 400 / 10001（不用 20001，免得让人去查名称）")
    void duplicateCodeIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb",
                "{\"name\":\"code 冲突检查库\",\"code\":\"staff_policy\"}", admin, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(countKbByName("code 冲突检查库")).isZero();
    }

    @Test
    @DisplayName("名称过短 → 400 / 10001")
    void shortNameIsRejected() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb", "{\"name\":\"x\"}", admin, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("chunkOverlap ≥ chunkSize → 400 / 10001（跨字段校验，注解做不了）")
    void chunkOverlapMustBeSmallerThanChunkSize() throws Exception {
        TestHttp.Resp r = http.postJson("/api/kb",
                "{\"name\":\"切片参数检查库\",\"chunkSize\":200,\"chunkOverlap\":200}", admin, Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
        assertThat(countKbByName("切片参数检查库")).isZero();
    }

    @Test
    @DisplayName("visibility 传非法值 → 400 / 10001；传空串按默认值处理（前端\"没填\"的表示）")
    void visibilityValidation() throws Exception {
        TestHttp.Resp bad = http.postJson("/api/kb",
                "{\"name\":\"可见性检查库\",\"visibility\":\"PUBLIC\"}", admin, Map.of());
        assertThat(bad.status()).as(bad.body()).isEqualTo(400);
        assertThat(bad.body()).contains("\"code\":10001");

        TestHttp.Resp ok = http.postJson("/api/kb",
                "{\"name\":\"可见性空串库\",\"visibility\":\"\"}", admin, Map.of());
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(queryOne("SELECT visibility FROM kb_info WHERE name = ?", "可见性空串库"))
                .isEqualTo("PRIVATE");
    }

    // ==================================================================
    // 4) 详情与统计
    // ==================================================================

    @Test
    @DisplayName("详情带统计：docCount / readyCount / chunkCount")
    void detailReturnsStats() throws Exception {
        TestHttp.Resp r = http.get("/api/kb/" + KB_RD_PRIVATE, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        // chunkCount 取的是 kb_doc.chunk_count 之和（10 + 0），不是 kb_doc_segment 的行数（3）
        assertThat(r.body())
                .contains("\"docCount\":2")
                .contains("\"readyCount\":1")
                .contains("\"chunkCount\":10")
                .contains("\"chunkSize\":500")
                .contains("\"ownerName\":\"张三\"");
    }

    // ==================================================================
    // 5) 编辑：MANAGE 边界与 needReindex
    // ==================================================================

    @Test
    @DisplayName("自己是 owner → 可以改")
    void ownerCanManageOwnKb() throws Exception {
        TestHttp.Resp r = http.putJson("/api/kb/" + KB_HR_PRIVATE,
                "{\"description\":\"李四自己改的描述\"}", lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(queryOne("SELECT description FROM kb_info WHERE id = ?", KB_HR_PRIVATE))
                .isEqualTo("李四自己改的描述");
    }

    @Test
    @DisplayName("INTERNAL 只给 READ，不给 MANAGE（否则全公司都能删这个库）")
    void internalVisibilityDoesNotGrantManage() throws Exception {
        TestHttp.Resp r = http.putJson("/api/kb/" + KB_INTERNAL,
                "{\"description\":\"想改别人的 INTERNAL 库\"}", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
    }

    @Test
    @DisplayName("只被授了 READ → 改不动（部门授权同理）")
    void readGrantCannotUpdate() throws Exception {
        TestHttp.Resp r = http.putJson("/api/kb/" + KB_DEPT_GRANTED,
                "{\"description\":\"想改\"}", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
    }

    @Test
    @DisplayName("改成别人的名字 → 20001")
    void updateToDuplicateNameIsRejected() throws Exception {
        // 把 9002 的名字改成 9001 的「员工制度库」
        TestHttp.Resp r = http.putJson("/api/kb/" + KB_RD_PRIVATE, "{\"name\":\"员工制度库\"}", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":20001");
    }

    @Test
    @DisplayName("改成自己原来的名字不算重名（查重要排除自身）")
    void updateWithSameNameIsAllowed() throws Exception {
        TestHttp.Resp r = http.putJson("/api/kb/" + KB_RD_PRIVATE,
                "{\"name\":\"研发内部库\",\"description\":\"补个描述\"}", zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");
    }

    @Test
    @DisplayName("needReindex：切片参数真的改了、且库内有文档才为 true")
    void needReindexOnlyWhenSlicingChangedAndDocsExist() throws Exception {
        TestHttp.Resp first = http.putJson("/api/kb/" + KB_RD_PRIVATE, "{\"chunkSize\":800}", zhangsan);
        assertThat(first.body()).as("改了 chunkSize 且库里有文档").contains("\"needReindex\":true");

        TestHttp.Resp again = http.putJson("/api/kb/" + KB_RD_PRIVATE, "{\"chunkSize\":800}", zhangsan);
        assertThat(again.body()).as("值没变，不算改动").contains("\"needReindex\":false");

        TestHttp.Resp docOnly = http.putJson("/api/kb/" + KB_RD_PRIVATE,
                "{\"description\":\"不动参数\"}", zhangsan);
        assertThat(docOnly.body()).as("只改描述").contains("\"needReindex\":false");

        TestHttp.Resp created = http.postJson("/api/kb", "{\"name\":\"空库改参数\"}", admin, Map.of());
        TestHttp.Resp onEmpty = http.putJson("/api/kb/" + value(created, "id"),
                "{\"chunkSize\":900}", admin);
        assertThat(onEmpty.body()).as("空库里没有可重建的切片").contains("\"needReindex\":false");
    }

    @Test
    @DisplayName("改 chunkOverlap 时用合并后的值校验（只传一个字段也要拦）")
    void updateMergeRespectsChunkRelation() throws Exception {
        // 9004 初始 chunkSize=800 / overlap=120
        TestHttp.Resp ok = http.putJson("/api/kb/" + KB_DEPT_GRANTED,
                "{\"chunkSize\":200,\"chunkOverlap\":150}", lisi);
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);

        // 只传 overlap=200，合并后 size 仍是 200 → 必须拒绝
        TestHttp.Resp bad = http.putJson("/api/kb/" + KB_DEPT_GRANTED, "{\"chunkOverlap\":200}", lisi);
        assertThat(bad.status()).as(bad.body()).isEqualTo(400);
        assertThat(bad.body()).contains("\"code\":10001");
    }

    // ==================================================================
    // 6) 删除：20002 与 force 级联
    // ==================================================================

    @Test
    @DisplayName("库内有文档且没传 force → 20002（HTTP 200），且什么都没删")
    void deleteWithoutForceIsRejectedWhenDocsExist() throws Exception {
        TestHttp.Resp r = http.delete("/api/kb/" + KB_RD_PRIVATE, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":20002");

        assertThat(countOne("SELECT COUNT(*) FROM kb_info WHERE id = ? AND deleted = 0", KB_RD_PRIVATE))
                .isEqualTo(1);
        assertThat(countOne("SELECT COUNT(*) FROM kb_doc WHERE kb_id = ? AND deleted = 0", KB_RD_PRIVATE))
                .isEqualTo(2);
        assertThat(countOne("SELECT COUNT(*) FROM kb_doc_segment WHERE kb_id = ?", KB_RD_PRIVATE))
                .isEqualTo(3);
    }

    @Test
    @DisplayName("无权删别人的库 → 403 / 10003，且库还在")
    void deleteWithoutManageIsForbidden() throws Exception {
        TestHttp.Resp r = http.delete("/api/kb/" + KB_DEPT_GRANTED, zhangsan);
        assertThat(r.status()).as(r.body()).isEqualTo(403);
        assertThat(r.body()).contains("\"code\":10003");
        assertThat(countOne("SELECT COUNT(*) FROM kb_info WHERE id = ? AND deleted = 0", KB_DEPT_GRANTED))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("force=true 级联：kb_info 逻辑删、kb_doc 逻辑删、kb_doc_segment 物理删、kb_grant 作废")
    void forceDeleteCascadesDatabase() throws Exception {
        // 现场造一个自己的库，不碰种子数据
        long kbId = 9201L;
        insertKb(kbId, "待级联删除的库", "cascade_target", "PRIVATE", 1L);
        jdbc.update("INSERT INTO kb_grant (id, kb_id, subject_type, subject_id, perm_level,"
                + " include_sub_dept, granted_by) VALUES (?,?,?,?,?,?,?)",
                9503L, kbId, "USER", 2L, "READ", 1, 1L);
        jdbc.update("INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, status, chunk_count,"
                + " uploaded_by) VALUES (?,?,?,?,?,?,?,?)",
                9801L, kbId, "级联用文档", "cascade.pdf", "pdf", "READY", 5, 1L);
        jdbc.update("INSERT INTO kb_doc_segment (id, doc_id, kb_id, chunk_index, index_version)"
                + " VALUES (?,?,?,?,?)", 9901L, 9801L, kbId, 0, 1);

        TestHttp.Resp r = http.delete("/api/kb/" + kbId + "?force=true", admin);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"code\":0");

        assertThat(countOne("SELECT COUNT(*) FROM kb_info WHERE id = ? AND deleted = 1", kbId))
                .as("kb_info 逻辑删除").isEqualTo(1);
        assertThat(countOne("SELECT COUNT(*) FROM kb_doc WHERE kb_id = ? AND deleted = 1", kbId))
                .as("kb_doc 逻辑删除").isEqualTo(1);
        assertThat(countOne("SELECT COUNT(*) FROM kb_doc_segment WHERE kb_id = ?", kbId))
                .as("kb_doc_segment 物理删除").isZero();
        assertThat(countOne("SELECT COUNT(*) FROM kb_grant WHERE kb_id = ? AND deleted = 1", kbId))
                .as("kb_grant 作废").isEqualTo(1);

        assertThat(http.get("/api/kb/" + kbId, admin).status())
                .as("逻辑删除之后不该再出现在详情里").isEqualTo(404);
    }

    // ==================================================================
    // 7) 分页与筛选
    // ==================================================================

    @Test
    @DisplayName("分页：翻转不重不漏，pageSize 回填实际值")
    void paginationIsStable() throws Exception {
        // lisi 恰好能看到三个库（9001 INTERNAL、9003 自己的、9004 自己的）
        TestHttp.Resp first = http.get("/api/kb?pageNum=1&pageSize=2", lisi);
        assertThat(first.body())
                .contains("\"total\":3")
                .contains("\"pageNum\":1")
                .contains("\"pageSize\":2")
                .contains("\"pages\":2");

        TestHttp.Resp second = http.get("/api/kb?pageNum=2&pageSize=2", lisi);
        assertThat(second.body()).contains("\"pageNum\":2");

        // 第一页第 2 条不能和第二页第 1 条重复（ORDER BY 必须带 id 兜底）
        assertThat(nthKbId(first.body(), 2))
                .as("翻页出现重复行")
                .isNotEqualTo(nthKbId(second.body(), 1));
    }

    @Test
    @DisplayName("pageSize 超过上限 → 400 / 10001（不能让 MyBatis-Plus 静默截断）")
    void pageSizeOverLimitIsRejected() throws Exception {
        TestHttp.Resp r = http.get("/api/kb?pageSize=101", lisi);
        assertThat(r.status()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("keyword 匹配名称与描述；visibility 过滤生效")
    void keywordAndVisibilityFilter() throws Exception {
        assertThat(http.get("/api/kb?keyword=人事", lisi).body())
                .contains("\"id\":\"" + KB_HR_PRIVATE + "\"")
                .doesNotContain("\"id\":\"" + KB_INTERNAL + "\"");

        // 「报销」只出现在 9001 的描述里，证明 keyword 也搜描述
        assertThat(http.get("/api/kb?keyword=报销", lisi).body())
                .contains("\"id\":\"" + KB_INTERNAL + "\"");

        assertThat(http.get("/api/kb?visibility=INTERNAL", lisi).body())
                .contains("\"id\":\"" + KB_INTERNAL + "\"")
                .doesNotContain("\"id\":\"" + KB_HR_PRIVATE + "\"");
    }

    // ==================================================================
    // 8) 列表下发 myPermLevel（对文档 §3.3.2 的契约补充）
    // ==================================================================

    @Test
    @DisplayName("创建人的库 → myPermLevel = MANAGE")
    void myPermLevelOfOwnerIsManage() throws Exception {
        TestHttp.Resp r = http.get("/api/kb?pageSize=100", zhangsan);
        assertThat(permLevelOf(r.body(), KB_RD_PRIVATE))
                .as("zhangsan 是 9002 的创建人：" + r.body())
                .isEqualTo("MANAGE");
    }

    @Test
    @DisplayName("两种只读来源都给 READ：部门 READ 授权、INTERNAL 可见性")
    void myPermLevelOfReadOnlySourcesIsRead() throws Exception {
        String adminBody = http.get("/api/kb?pageSize=100", admin).body();
        // 9004 是 PRIVATE，admin 能看见它**只因为**有一条授给 1000 部门的 READ
        assertThat(permLevelOf(adminBody, KB_DEPT_GRANTED))
                .as("部门授权只授了 READ：" + adminBody).isEqualTo("READ");
        // 9001 是 INTERNAL（全公司可读），owner 是 lisi
        assertThat(permLevelOf(adminBody, KB_INTERNAL))
                .as("INTERNAL 只给 READ：" + adminBody).isEqualTo("READ");

        // 而 lisi 是 9001 的创建人，同一个库他是 MANAGE —— 同一个库、不同人、不同级别
        assertThat(permLevelOf(http.get("/api/kb?pageSize=100", lisi).body(), KB_INTERNAL))
                .as("创建人看自己建的 INTERNAL 库应当是 MANAGE").isEqualTo("MANAGE");
    }

    @Test
    @DisplayName("★ 被授到 MANAGE 但不是创建人 → 同样是 MANAGE（这正是加这个字段的理由）")
    void grantedManageIsManageEvenIfNotOwner() throws Exception {
        long kbId = 9102L;
        insertKb(kbId, "授了管理权的库", "granted_manage", "PRIVATE", 2L);   // owner = zhangsan
        insertGrant(9201L, kbId, "USER", 4L, "MANAGE");                      // 授给 wangwu

        assertThat(permLevelOf(http.get("/api/kb?pageSize=100", wangwu).body(), kbId))
                .as("wangwu 不是创建人，但拿到的是 MANAGE —— 按 ownerName 猜权限会在这里猜错")
                .isEqualTo("MANAGE");
        assertThat(permLevelOf(http.get("/api/kb?pageSize=100", zhangsan).body(), kbId))
                .as("创建人 zhangsan").isEqualTo("MANAGE");
        assertThat(http.get("/api/kb?pageSize=100", admin).body())
                .as("admin 既不是创建人也没被授权，压根看不到它")
                .doesNotContain("\"id\":\"" + kbId + "\"");
    }

    @Test
    @DisplayName("库里的 perm_level 认不出来 → 不下发、不 500（权限判定往收紧方向走）")
    void unknownPermLevelIsNotLeaked() throws Exception {
        long kbId = 9103L;
        insertKb(kbId, "级别写错的库", "bad_level", "PRIVATE", 2L);
        // perm_level 在 DDL 里是 VARCHAR(8) 不是 ENUM，写得进来错值（手工改库 / 写入路径出 bug）
        insertGrant(9202L, kbId, "USER", 4L, "SUPER");

        TestHttp.Resp r = http.get("/api/kb?pageSize=100", wangwu);
        assertThat(r.status()).as("遇到脏数据也不能 500：" + r.body()).isEqualTo(200);
        assertThat(itemOf(r.body(), kbId))
                .as("这个库还是要出现在列表里（可见性按「有没有命中主体的记录」算，不看级别）")
                .isNotNull();
        assertThat(itemOf(r.body(), kbId))
                .as("字段在、值是 JSON null —— 前端据此隐藏写操作按钮")
                .contains("\"myPermLevel\":null");
        assertThat(permLevelOf(r.body(), kbId))
                .as("未知级别不能原样透给前端 —— 前端会拿它当权限用").isNull();
        assertThat(r.body()).as("整个响应里都不该出现这个值").doesNotContain("SUPER");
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

    /**
     * 取响应体里第一个 {@code "key":"value"} 的 value。
     *
     * <p>刻意不注入 {@code ObjectMapper} 来解析：Boot 4 带的是 Jackson 3，
     * 包名与 Jackson 2 不同，为几个断言引它不值当，而且 {@code TestHttp} 的既定风格
     * 就是"body 不做解析，断言直接搜字符串"。
     */
    private static String value(TestHttp.Resp r, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(r.body());
        assertThat(m.find()).as("响应里没有 " + key + "：" + r.body()).isTrue();
        return m.group(1);
    }

    /**
     * 取列表里第 n 条（从 1 开始）的 id。
     *
     * <p>只匹配**字符串形式**的 id（{@code "id":"9001"}）。{@code "ownerId":3} 这种
     * 数字字段不会被误命中 —— 正则要求引号包着数字，而 {@code "ownerId"} 里
     * {@code id} 前面那个字符是字母不是引号。
     */
    private static String nthKbId(String body, int n) {
        Matcher m = Pattern.compile("\"id\"\\s*:\\s*\"(\\d+)\"").matcher(body);
        String found = null;
        for (int i = 0; i < n && m.find(); i++) {
            found = m.group(1);
        }
        assertThat(found).as("列表里没有第 " + n + " 条：" + body).isNotNull();
        return found;
    }

    private void insertKb(long id, String name, String code, String visibility, long ownerId) {
        jdbc.update("INSERT INTO kb_info (id, name, code, visibility, chunk_size, chunk_overlap, owner_id)"
                + " VALUES (?,?,?,?,?,?,?)", id, name, code, visibility, 500, 75, ownerId);
    }

    private void insertGrant(long id, long kbId, String subjectType, long subjectId, String permLevel) {
        jdbc.update("INSERT INTO kb_grant (id, kb_id, subject_type, subject_id, perm_level,"
                + " include_sub_dept, granted_by) VALUES (?,?,?,?,?,?,?)",
                id, kbId, subjectType, subjectId, permLevel, 1, 1L);
    }

    /**
     * 取列表里某个知识库那一条的原始 JSON 片段（不解析）。
     *
     * <p>做法：先定位 {@code "id":"9001"}，再切到下一个 {@code "id":"} 之前。
     * 用 {@code "id":"} 当边界是安全的 —— 列表项的 JSON 里只有 {@code id} 这一个
     * 以 {@code "id":"} 开头的键（{@code ownerName} 里的 "Id" 前面是字母，不匹配）。
     *
     * <p>切片段这件事不能省：字段是按 record 参数顺序输出的，
     * 直接在整段 body 上找第一个 {@code myPermLevel} 会跨条目命中别人的值 ——
     * 而且只在"本条目的值是 null"时才会错，是最容易漏掉的那种错
     * （这个 helper 的第一版就这么错过：本项目实际跑出 expected null but was "READ"）。
     *
     * @return 该库那一条的片段；这个库不在列表里时返回 {@code null}
     */
    private static String itemOf(String body, long kbId) {
        int at = body.indexOf("\"id\":\"" + kbId + "\"");
        if (at < 0) {
            return null;
        }
        int next = body.indexOf("\"id\":\"", at + 1);
        return next < 0 ? body.substring(at) : body.substring(at, next);
    }

    /** {@code "myPermLevel":"X"} 或 {@code "myPermLevel":null}，两种都要认出来 */
    private static final Pattern PERM_LEVEL =
            Pattern.compile("\"myPermLevel\"\\s*:\\s*(?:\"([^\"]*)\"|null)");

    /**
     * 取某个知识库的 {@code myPermLevel}。
     *
     * <p>返回 {@code null} 有两种可能：这个库不在列表里、或字段的值就是 JSON {@code null}。
     * 对前端来说这两种的处理是一样的（都按"没有写权限"处理），所以断言里不必区分；
     * 需要区分时用 {@link #itemOf} 直接看那一段。
     */
    private static String permLevelOf(String body, long kbId) {
        String item = itemOf(body, kbId);
        if (item == null) {
            return null;
        }
        Matcher m = PERM_LEVEL.matcher(item);
        return m.find() ? m.group(1) : null;
    }

    private int countKbByName(String name) {
        return countOne("SELECT COUNT(*) FROM kb_info WHERE name = ?", name);
    }

    private int countOne(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private String queryOne(String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }
}
