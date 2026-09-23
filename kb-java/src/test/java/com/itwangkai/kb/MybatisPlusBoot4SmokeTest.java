package com.itwangkai.kb;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.itwangkai.kb.modules.demo.entity.DemoUser;
import com.itwangkai.kb.modules.demo.mapper.DemoUserMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MyBatis-Plus × Spring Boot 4 兼容性冒烟测试。
 *
 * <p>目的不是测业务，而是用可执行的证据回答一个问题：
 * <b>MyBatis-Plus 3.5.17 在 Spring Boot 4.0.8 上到底能不能正常自动装配并跑 SQL。</b>
 *
 * <p>两条断言缺一不可：
 * <ol>
 *   <li>容器里的 {@link SqlSessionFactory} 的 Configuration 必须是
 *       {@link MybatisConfiguration}（MyBatis-Plus 的类），而不是原生 MyBatis 的
 *       {@code org.apache.ibatis.session.Configuration}。若是后者，说明
 *       MyBatis-Plus 的自动配置没生效，只是官方 MyBatis 顶了上来。</li>
 *   <li>用 {@code BaseMapper} 白拿的 CRUD 方法真的能落库、能查回来。</li>
 * </ol>
 *
 * <p>环境用 H2 内存库（MODE=MySQL），不依赖本机 MySQL 是否启动，也不写任何真实数据。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("mpdemo")
class MybatisPlusBoot4SmokeTest {

    @Autowired
    private DemoUserMapper demoUserMapper;

    @Autowired
    private SqlSessionFactory sqlSessionFactory;

    @Test
    @DisplayName("SqlSessionFactory 由 MyBatis-Plus 创建，不是原生 MyBatis")
    void sqlSessionFactoryComesFromMybatisPlus() {
        Object configuration = sqlSessionFactory.getConfiguration();
        System.out.println("[SMOKE] SqlSessionFactory class = " + sqlSessionFactory.getClass().getName());
        System.out.println("[SMOKE] Configuration    class = " + configuration.getClass().getName());
        assertThat(configuration)
                .as("Configuration 必须是 MyBatis-Plus 的 MybatisConfiguration，"
                        + "否则说明 mybatis-plus-spring-boot4-starter 未生效")
                .isInstanceOf(MybatisConfiguration.class);

        assertThat(sqlSessionFactory.getConfiguration())
                .isInstanceOf(MybatisConfiguration.class);
    }

    @Test
    @DisplayName("BaseMapper 单表 CRUD 可以真实执行")
    void baseMapperCrudWorks() {
        DemoUser u = new DemoUser();
        u.setUsername("kai");
        u.setDisplayName("Kai 冒烟测试");
        u.setCreatedAt(LocalDateTime.now());

        int inserted = demoUserMapper.insert(u);
        System.out.println("[SMOKE] insert rows = " + inserted + ", generated id = " + u.getId());
        assertThat(inserted).isEqualTo(1);
        assertThat(u.getId()).as("IdType.AUTO 应回填自增主键").isNotNull();

        DemoUser loaded = demoUserMapper.selectById(u.getId());
        System.out.println("[SMOKE] selectById -> " + loaded);
        assertThat(loaded).isNotNull();
        assertThat(loaded.getUsername()).isEqualTo("kai");
        assertThat(loaded.getDisplayName()).isEqualTo("Kai 冒烟测试");

        List<DemoUser> list = demoUserMapper.selectList(
                new LambdaQueryWrapper<DemoUser>().eq(DemoUser::getUsername, "kai"));
        System.out.println("[SMOKE] selectList size = " + list.size());
        assertThat(list).hasSize(1);

        int deleted = demoUserMapper.deleteById(u.getId());
        System.out.println("[SMOKE] deleteById rows = " + deleted);
        assertThat(deleted).isEqualTo(1);
        assertThat(demoUserMapper.selectById(u.getId())).isNull();
    }
}
