package com.itwangkai.kb.common.entity;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.kb.entity.KbGrant;
import com.itwangkai.kb.modules.kb.entity.KbInfo;
import com.itwangkai.kb.modules.kb.mapper.KbGrantMapper;
import com.itwangkai.kb.modules.kb.mapper.KbInfoMapper;
import com.itwangkai.kb.modules.user.entity.SysDept;
import com.itwangkai.kb.modules.user.entity.SysUser;
import com.itwangkai.kb.modules.user.mapper.SysDeptMapper;
import com.itwangkai.kb.modules.user.mapper.SysUserMapper;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 实体映射契约：<b>{@code updatedAt} 永远不许出现在 {@code updateById} 的 SET 子句里</b>。
 *
 * <p><b>为什么要有这个测试.</b> MySQL 的 {@code ON UPDATE CURRENT_TIMESTAMP}
 * 只在「该列没有出现在 SET 子句里」时才自动填值。而 MyBatis-Plus 的
 * {@code updateById(entity)} 会把实体里所有非 null 字段写进 SET ——
 * 实体是从库里查出来的，{@code updatedAt} 一定非 null，于是它被显式写回<b>旧值</b>，
 * ON UPDATE 完全不生效。表现为「改了数据但 updated_at 不动」。
 *
 * <p><b>为什么不用断言"时间戳变了".</b> H2 没有 ON UPDATE 语义（见
 * {@code schema-kbdemo.sql} 头部那段说明），所以"值有没有往前走"只能在真库上验 ——
 * 那是 {@code tools/verify/password_flow.py} 末尾那条断言的活。
 * 这里测的是<b>根因</b>：SET 子句里到底有没有 {@code updated_at}。
 * 用真实的 MyBatis 拦截器抓真实执行的 SQL，不是反射看注解 ——
 * 注解写了但策略没生效这类事，只有看 SQL 才发现得了。
 *
 * <p><b>每条用例都带一个对照组.</b> 断言「SQL 里没有 {@code updated_at}」时，
 * 必须同时断言「SQL 里有这次改的那个字段」，否则一旦 SQL 抓取本身失效
 * （拦截器没注册、语句 id 变了），整条断言会变成一个恒真的空转 ——
 * 那种"绿得毫无意义"的断言比没有断言更危险（见 LESSONS 8）。
 *
 * <p><b>为什么四个实体都测.</b> {@code SysUser} 是**真的会被踩**的（编辑用户 / 禁用 /
 * 重置密码 / 自助改密四条路径都是"查出来改几笔再 updateById"）；
 * {@code SysDept} 与 {@code KbGrant} 眼下没有 updateById 的调用方，属于潜伏位 ——
 * 今天测它们不花额外成本，等哪天有人加了"重命名部门"再发现就晚了。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("kbdemo")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("updatedAt 契约：不许被 updateById 写回（否则 MySQL 的 ON UPDATE 不触发）")
@SuppressWarnings({"rawtypes", "unchecked"})
class UpdatedAtNotWrittenOnUpdateTest {

    @Autowired
    private SysUserMapper sysUserMapper;

    @Autowired
    private SysDeptMapper sysDeptMapper;

    @Autowired
    private KbInfoMapper kbInfoMapper;

    @Autowired
    private KbGrantMapper kbGrantMapper;

    @Autowired
    private SqlRecorder recorder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 一条用例：往哪张表插、改哪个字段、对照列叫什么。 */
    private record Case(String entity, String table, BaseMapper mapper,
                        Supplier<Object> fresh, Consumer<Object> mutate, String controlColumn) {
    }

    Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of(new Case("SysUser", "sys_user", sysUserMapper,
                        () -> {
                            SysUser u = new SysUser();
                            u.setUsername("updated_at_probe");
                            u.setPassword("not-a-real-hash");
                            u.setNickname("改之前");
                            return u;
                        },
                        o -> ((SysUser) o).setNickname("改之后"), "nickname")),

                Arguments.of(new Case("SysDept", "sys_dept", sysDeptMapper,
                        () -> {
                            SysDept d = new SysDept();
                            d.setParentId(SysDept.ROOT_PARENT_ID);
                            d.setName("更新探测部门");
                            d.setSort(99);
                            return d;
                        },
                        o -> ((SysDept) o).setName("更新探测部门（改）"), "name")),

                Arguments.of(new Case("KbInfo", "kb_info", kbInfoMapper,
                        () -> {
                            KbInfo k = new KbInfo();
                            k.setName("更新探测库");
                            k.setCode("updated-at-probe");
                            k.setVisibility("PRIVATE");
                            k.setOwnerId(1L);
                            k.setDescription("改之前");
                            return k;
                        },
                        o -> ((KbInfo) o).setDescription("改之后"), "description")),

                Arguments.of(new Case("KbGrant", "kb_grant", kbGrantMapper,
                        () -> {
                            KbGrant g = new KbGrant();
                            g.setKbId(9001L);
                            g.setSubjectType(KbGrant.SUBJECT_USER);
                            g.setSubjectId(9002L);
                            g.setPermLevel(KbGrant.PERM_READ);
                            g.setIncludeSubDept(1);
                            g.setGrantedBy(1L);
                            return g;
                        },
                        o -> ((KbGrant) o).setPermLevel(KbGrant.PERM_WRITE), "perm_level")));
    }

    @ParameterizedTest(name = "{0}.updatedAt 不在 updateById 的 SET 子句里")
    @MethodSource("cases")
    void updatedAtIsNotWrittenBack(Case c) throws Exception {
        Object fresh = c.fresh().get();
        c.mapper().insert(fresh);
        long id = idOf(fresh);
        try {
            // 关键前提：实体必须是**从库里查回来的**，这样 updatedAt 才非 null，
            // 才会被 MyBatis-Plus 当成"要写回的字段"。直接 new 一个再改，是复现不出这个 bug 的。
            Object loaded = c.mapper().selectById(id);
            assertThat(updatedAtOf(loaded))
                    .as("前提不成立：查回来的实体 updatedAt 是 null，这条用例就证明不了任何事")
                    .isNotNull();

            c.mutate().accept(loaded);
            recorder.clear();
            c.mapper().updateById(loaded);

            String sql = recorder.lastUpdateSql();
            assertThat(sql).as("没抓到 UPDATE 语句，说明拦截器没生效 —— 下面的断言会变成空转").isNotNull();

            // 对照组：这次真的改了一个普通字段，它必须在 SET 里。
            // 少了这一条，"没有 updated_at"可能只是因为 SQL 压根没抓到。
            assertThat(sql)
                    .as("对照：被修改的 %s 必须出现在 SET 子句里，实际 SQL = %s", c.controlColumn(), sql)
                    .contains(c.controlColumn());

            assertThat(sql)
                    .as("%s#updatedAt 被显式写回了 SET，MySQL 的 ON UPDATE 就不会触发。"
                            + "修法：字段上加 @TableField(updateStrategy = FieldStrategy.NEVER)。实际 SQL = %s",
                            c.entity(), sql)
                    .doesNotContain("updated_at");
        } finally {
            // H2 是内存库、且 kbdemo profile 的上下文被多个测试类共用，
            // 留下残行可能影响别的测试的计数断言（逻辑删除还会留下 deleted=1 的痕迹），
            // 所以这里走物理删除而不是 mapper.deleteById。
            jdbcTemplate.update("DELETE FROM " + c.table() + " WHERE id = ?", id);
        }
    }

    private static long idOf(Object entity) throws Exception {
        Method getId = entity.getClass().getMethod("getId");
        return (Long) getId.invoke(entity);
    }

    private static Object updatedAtOf(Object entity) throws Exception {
        Method getUpdatedAt = entity.getClass().getMethod("getUpdatedAt");
        return getUpdatedAt.invoke(entity);
    }

    // ---------- SQL 抓取 ----------

    /**
     * 把真实执行的 UPDATE 语句截下来。
     *
     * <p>它是 {@code Interceptor} Bean，会被 MyBatis 自动挂进插件链
     * （和项目里那个 {@code MybatisPlusInterceptor} 并列）。
     */
    @Intercepts(@Signature(type = Executor.class, method = "update",
            args = {MappedStatement.class, Object.class}))
    static class SqlRecorder implements Interceptor {

        private final List<String> updates = new ArrayList<>();

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            MappedStatement ms = (MappedStatement) invocation.getArgs()[0];
            Object parameter = invocation.getArgs()[1];
            updates.add(ms.getId() + " >> " + ms.getBoundSql(parameter).getSql());
            return invocation.proceed();
        }

        void clear() {
            updates.clear();
        }

        String lastUpdateSql() {
            return updates.isEmpty() ? null : updates.get(updates.size() - 1);
        }
    }

    @TestConfiguration
    static class RecorderConfig {

        @Bean
        SqlRecorder sqlRecorder() {
            return new SqlRecorder();
        }
    }
}
