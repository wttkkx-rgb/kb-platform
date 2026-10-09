package com.itwangkai.kb;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.itwangkai.kb.modules.demo.entity.DemoUser;
import com.itwangkai.kb.modules.demo.mapper.DemoUserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分页拦截器是否真的生效 —— 用可执行的证据回答，而不是"配置写了所以应该没问题"。
 *
 * <p>为什么不能只看配置：{@code mybatis-plus-jsqlparser} 依赖在 pom 里、
 * {@code PageResult} 也写好了，但分页能力来自 {@code MybatisPlusInterceptor} 这个 Bean。
 * 少了它，{@code selectPage} 不会拼 LIMIT、也不会跑 COUNT，<b>而且不报错</b>——
 * 拿到的是一页的"长相"和全表的数据。所以必须断言"实际取回了几行"。
 *
 * <p>环境用 H2 内存库（MODE=MySQL），不依赖本机 MySQL，也不碰任何真实数据。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("mpdemo")
class MybatisPlusPaginationTest {

    /** 造 5 行，用 2 行一页 —— 除不尽，才能顺带验出最后一页不满的情况 */
    private static final int ROWS = 5;
    private static final int PAGE_SIZE = 2;

    @Autowired
    private DemoUserMapper demoUserMapper;

    @BeforeEach
    void seed() {
        demoUserMapper.delete(null);
        for (int i = 1; i <= ROWS; i++) {
            DemoUser u = new DemoUser();
            u.setUsername("page-user-" + i);
            u.setDisplayName("第 " + i + " 个");
            u.setCreatedAt(LocalDateTime.now());
            demoUserMapper.insert(u);
        }
        assertThat(demoUserMapper.selectCount(null)).isEqualTo(ROWS);
    }

    @Test
    @DisplayName("selectPage 真的切页：单页只返回 2 行，且总数来自 COUNT")
    void selectPageSlicesRowsAndReportsTotal() {
        Page<DemoUser> page1 = demoUserMapper.selectPage(new Page<>(1, PAGE_SIZE), null);
        System.out.printf("[PAGE] 第1页 total=%d records=%d pages=%d%n",
                page1.getTotal(), page1.getRecords().size(), page1.getPages());

        assertThat(page1.getTotal())
                .as("total 必须等于真实行数；拦截器没启用时它是 0")
                .isEqualTo(ROWS);
        assertThat(page1.getRecords())
                .as("第 1 页必须只取 2 行；拦截器没启用时会取回全部 5 行")
                .hasSize(PAGE_SIZE);
        assertThat(page1.getPages()).isEqualTo(3);

        Page<DemoUser> page3 = demoUserMapper.selectPage(new Page<>(3, PAGE_SIZE), null);
        System.out.printf("[PAGE] 第3页 records=%d%n", page3.getRecords().size());
        assertThat(page3.getRecords())
                .as("最后一页只有 1 行（5 = 2 + 2 + 1）")
                .hasSize(1);
    }

    @Test
    @DisplayName("逐页翻完：3 页拼起来恰好覆盖 5 行，不重不漏")
    void pagesCoverEveryRowExactlyOnce() {
        List<Long> collected = new ArrayList<>();
        for (long pageNum = 1; pageNum <= 3; pageNum++) {
            List<DemoUser> records = demoUserMapper.selectPage(new Page<>(pageNum, PAGE_SIZE), null).getRecords();
            records.forEach(u -> collected.add(u.getId()));
        }
        System.out.println("[PAGE] 三页 id 收集结果 = " + collected);

        assertThat(collected)
                .as("行数必须正好 5；重复说明 LIMIT 少了 OFFSET，缺失说明页数算错")
                .hasSize(ROWS)
                .doesNotHaveDuplicates();
        assertThat(collected).isEqualTo(demoUserMapper.selectList(null).stream().map(DemoUser::getId).toList());
    }

    @Test
    @DisplayName("越界保护：pageSize 超过上限 500 会被静默截断，不抛异常、不打日志")
    void pageSizeIsSilentlyCappedAtMaxLimit() {
        Page<DemoUser> big = demoUserMapper.selectPage(new Page<>(1, 1000), null);
        System.out.printf("[PAGE] 请求 size=1000 -> 实际 size=%d, records=%d%n",
                big.getSize(), big.getRecords().size());

        assertThat(big.getSize())
                .as("实测结论：MyBatis-Plus 不抛异常也不打日志，只是把 size 改成 maxLimit")
                .isEqualTo(500L);
    }
}
