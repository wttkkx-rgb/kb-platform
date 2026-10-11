package com.itwangkai.kb.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 登录限流配置，绑定 {@code kb.login-rate-limit.*}。
 *
 * <p>注册方式见 {@code security/SecurityConfig} 上的 {@code @EnableConfigurationProperties}。
 *
 * <p><b>与文档的偏离，这里必须写清楚</b>：接口文档 §1.4 把 {@code 10005 请求过于频繁}
 * 的触发场景标成「Redis 限流命中」。本机没有 Redis（也没装 Docker），
 * 所以实现是<b>单实例进程内</b>的滑动窗口。这意味着三件事，都不是小问题：
 * <ol>
 *   <li><b>多实例部署时形同虚设</b> —— 4 个实例就是 4 倍阈值，攻击者轮流打即可绕过。</li>
 *   <li><b>重启即清零</b> —— 部署/重启后正在生效的锁定状态会消失。</li>
 *   <li><b>扩容不会共享计数</b> —— 将来上 Redis 时，把 {@code LoginRateLimiter}
 *       的实现换成 Redis 的滑动窗口即可，接口不用动。</li>
 * </ol>
 * 这些取舍是刻意选的：先把「登录接口可以被无限次爆破」这个更严重的问题堵上，
 * 代价是单实例语义。等有了 Redis 再换实现。
 */
@Data
@ConfigurationProperties(prefix = "kb.login-rate-limit")
public class LoginRateLimitProperties {

    /**
     * 总开关。<b>不要在生产里设成 false</b> —— 关掉它等于允许无限次密码爆破。
     *
     * <p>留这个开关主要是给测试用：想验证"没有限流时的行为"（比如连打 6 次登录失败
     * 应该拿到第 6 次 10002 而不是 10005）就得能单独关掉它。
     */
    private boolean enabled = true;

    /**
     * 同一账号在窗口内允许的连续失败次数。达到这个次数后，<b>下一次</b>尝试才被拒。
     *
     * <p>默认 5：正常人手滑两三次很常见，5 次留了余量；对爆破来说 5 次/5 分钟
     * 意味着字典攻击的速率被压到实际上不可用。
     */
    private int maxFailuresPerAccount = 5;

    /** 账号维度的滑动窗口（秒）。窗口一过，最早的失败记录自己就失效了，不需要人工解锁 */
    private int accountWindowSeconds = 300;

    /**
     * 同一来源 IP 在窗口内允许的连续失败次数。
     *
     * <p><b>为什么账号维度之外还要有 IP 维度</b>：攻击者用一份用户名列表横扫时，
     * 每个账号只试 1~2 次，账号维度永远达不到 5 次，完全绕开。
     *
     * <p>默认 20 比账号维度宽得多，因为 IP 维度有"误伤合法用户"的风险 ——
     * 公司出口 NAT 后面可能是一整栋楼共用同一个公网 IP。
     */
    private int maxFailuresPerIp = 20;

    /** IP 维度的滑动窗口（秒） */
    private int ipWindowSeconds = 300;

    /**
     * 追踪表最多保留多少个 key（账号 + IP 合计）。
     *
     * <p>滑动窗口需要为每个失败主体留一条记录，如果不封顶，
     * 攻击者可以持续发送<b>不同的用户名</b>把内存撑爆（每个 key 都要分配一个队列）。
     * 达到上限后新主体不再被追踪（已存在的继续计数），并在日志里留一条 WARN。
     *
     * <p>注意这个降级是"安全侧还是可用侧"的取舍：宁可漏掉几个新账号的计数，
     * 也不接受内存被拖垮；此时 IP 维度仍然在挡（攻击者的 IP 一定是已存在的 key）。
     */
    private int maxTrackedKeys = 20_000;
}
