package com.itwangkai.kb.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 内部回调的共享密钥配置，绑定 {@code kb.internal.*}。
 *
 * <p>注册方式见 {@code security/SecurityConfig} 上的 {@code @EnableConfigurationProperties}。
 *
 * <p><b>它不是 JWT，别往这个方向改。</b>{@code /internal/**} 的调用方是 Python 服务
 * （{@code kb-ai}），它没有用户身份，也不需要签发 / 过期 / 续期 / 拉黑那一整套。
 * 文档 §1.2 的约定就是两边共享一个字符串放在 {@code X-Internal-Token} 里，
 * 与 JWT 体系完全隔离 —— 拿一个普通用户的 token 打 {@code /internal/**} 是打不通的
 * （有 {@code InternalTokenWebTest} 钉住）。
 */
@Data
@ConfigurationProperties(prefix = "kb.internal")
public class InternalProperties {

    /**
     * 服务间共享密钥，放在 {@code X-Internal-Token} 请求头里。
     *
     * <p>开发默认值写在 {@code application-dev.yml} 里（那个文件是<b>提交进仓库</b>的，
     * 所以默认值等于公开）。真实环境必须覆盖：
     * <pre>set KB__INTERNAL__TOKEN=&lt;你自己的随机串&gt;</pre>
     *
     * <p>缺失或过短会<b>直接启动失败</b>，不静默降级 —— 校验在
     * {@code security/InternalTokenFilter} 的构造器里，与 {@code JwtTokenProvider} 同一套思路。
     */
    private String token;
}
