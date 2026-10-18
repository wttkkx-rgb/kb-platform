package com.itwangkai.kb.infra.storage;

import com.itwangkai.kb.config.properties.StorageProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 存储层的配置装配。
 *
 * <p><b>为什么单独建一个 {@code @Configuration} 只为了注册一个 properties 类</b>：
 * 与 {@code RestClientConfig} 注册 {@code AiProperties}、
 * {@code SecurityConfig} 注册 {@code InternalProperties} / {@code JwtProperties} /
 * {@code LoginRateLimitProperties} 是同一个约定 ——
 * <b>配置属性跟着它真正的使用者走</b>。
 *
 * <p>换成 {@code KbApplication} 上一个全局 {@code @ConfigurationPropertiesScan} 会少写这个类，
 * 但代价是"某个 properties 类被扫描进来了、却没有任何 Bean 使用它"这件事变得不可见：
 * 改一个没人读的配置项，既不报错也不生效。按使用方注册，一个没人用的 properties 类
 * 就真的不会被注册。
 *
 * <p>{@link LocalDiskStorage} 自己标了 {@code @Component}，不在这里声明成 {@code @Bean} ——
 * 它的构造函数需要做校验并打日志（解析后的绝对路径），
 * 用构造器注入的组件比工厂方法更容易读懂"它依赖什么、什么时候校验"。
 * 将来接 MinIO 时，这里会多一个 {@code @Bean} + {@code @ConditionalOnProperty}
 * 在两种实现之间选，而调用方（{@code DocServiceImpl}）不用改。
 */
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfig {
}
