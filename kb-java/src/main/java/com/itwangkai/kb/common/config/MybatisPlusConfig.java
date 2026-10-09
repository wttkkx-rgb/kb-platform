package com.itwangkai.kb.common.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 插件装配。
 *
 * <p><b>为什么必须有这个类</b>：pom 里引了 {@code mybatis-plus-jsqlparser}、
 * {@code PageResult} 也写好了，但分页是<b>靠插件实现的</b>——
 * {@code PaginationInnerInterceptor} 要在执行查询前改写 SQL（加 LIMIT）并额外跑一次 COUNT。
 * 这个插件不注册，{@code selectPage} 就完全退化成不带 LIMIT 的普通查询：
 * 你以为拿到的是一页，实际是全表。而且它不报错，只是悄悄变慢、悄悄多返回数据。
 *
 * <p>反过来，这个 Bean 一旦存在，说明"分页能力已启用"这件事就有了可验证的落点
 * —— 见 {@code MybatisPlusPaginationTest}。
 */
@Configuration
public class MybatisPlusConfig {

    /**
     * 单页行数上限，挡住 {@code ?pageSize=999999} 这类把整库拖出来的请求。
     *
     * <p><b>实测行为（2026-10-09，H2 + MySQL 方言）</b>：超限时 MyBatis-Plus
     * <b>不抛异常、也不打任何日志</b>，只是把 {@code Page.size} 悄悄改成 500
     * （请求 1000 → 实际 500），SQL 照常执行。
     *
     * <p>所以这里只是最后一道兜底，<b>不能当校验用</b>：真写业务接口时，pageSize 还得在
     * Controller 入参上用 {@code @Max(500)} 明确拒绝，让调用方知道参数错了。
     * 另外 service 层回填 {@code PageResult.pageSize} 时要取 {@code page.getSize()}（实际值），
     * 不要回填请求里的原值 —— 否则前端请求 1000、实际拿 500，返回体里却写着 1000，谁也看不出被截断了。
     */
    private static final long MAX_PAGE_SIZE = 500L;

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(paginationInnerInterceptor());
        return interceptor;
    }

    private PaginationInnerInterceptor paginationInnerInterceptor() {
        // 本项目只用 MySQL，显式指定方言比让 MyBatis-Plus 每次去嗅探 JDBC URL 更快也更确定
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit(MAX_PAGE_SIZE);
        // 页码越界时不悄悄回到第一页：返回空列表，前端才不会以为「翻到第 99 页又看到第 1 页的数据」
        pagination.setOverflow(false);
        return pagination;
    }
}
