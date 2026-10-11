package com.itwangkai.kb.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * JWT 相关配置，绑定 {@code kb.jwt.*}。
 *
 * <p>注册方式见 {@code security/SecurityConfig} 上的
 * {@code @EnableConfigurationProperties}。
 */
@Data
@ConfigurationProperties(prefix = "kb.jwt")
public class JwtProperties {

    /**
     * 签名密钥（HS256）。
     *
     * <p><b>长度硬要求：至少 32 字节</b>（256 bit）。HS256 的密钥短于这个长度，
     * jjwt 会直接抛 {@code WeakKeyException} 拒绝启动 —— 这是好事，别绕过它。
     * 用中文/emoji 当密钥时要按 UTF-8 字节数算，不是字符数。
     *
     * <p>开发默认值写在 {@code application-dev.yml} 里（公开的），
     * <b>生产必须用环境变量覆盖</b>，见 {@code application-local.yml.example} 的说明。
     */
    private String secret;

    /** 有效期（秒）。文档 §3.1.1 约定默认 7200（2 小时）。 */
    private long expireSeconds = 7200L;

    /** 签发者标识，写进 JWT 的 iss，解析时校验，避免拿到别的服务签的 token。 */
    private String issuer = "kb-java";
}
