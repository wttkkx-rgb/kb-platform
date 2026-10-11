package com.itwangkai.kb.security;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.LoginRateLimitProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 登录限流的行为契约。纯逻辑测试，不起 Spring 上下文。
 *
 * <p><b>时钟是假的</b>：窗口过期、解锁倒计时这类行为如果靠 {@code Thread.sleep} 验，
 * 一个用例就要睡上一分钟，实际不会有人跑。这里用子类覆写 {@link LoginRateLimiter#now()}，
 * 直接把时间往前推 —— 所以那些方法必须是包级可见、类也不能是 final。
 *
 * <p>阈值全部调小（账号 3 次 / IP 4 次 / 窗口 60 秒），让断言一眼能算出来，
 * 而不是"看默认值 5 次所以循环 5 遍"。
 */
@DisplayName("登录限流：账号与 IP 双维度滑动窗口")
class LoginRateLimiterTest {

    private static final long SECOND = 1000L;

    private LoginRateLimitProperties properties;
    private FakeClockLimiter limiter;

    @BeforeEach
    void setUp() {
        properties = new LoginRateLimitProperties();
        properties.setMaxFailuresPerAccount(3);
        properties.setAccountWindowSeconds(60);
        properties.setMaxFailuresPerIp(4);
        properties.setIpWindowSeconds(60);
        limiter = new FakeClockLimiter(properties);
    }

    /** 可控时钟 */
    private static final class FakeClockLimiter extends LoginRateLimiter {

        private long millis = 1_700_000_000_000L;

        FakeClockLimiter(LoginRateLimitProperties properties) {
            super(properties);
        }

        @Override
        long now() {
            return millis;
        }

        void advanceSeconds(long seconds) {
            this.millis += seconds * SECOND;
        }
    }

    /** 模拟「连续失败 n 次」：每次都先过检查再记账，跟真实登录流程顺序一致 */
    private void failTimes(String username, String ip, int times) {
        for (int i = 0; i < times; i++) {
            limiter.checkAllowed(username, ip);
            limiter.recordFailure(username, ip);
        }
    }

    private String blockMessage(String username, String ip) {
        try {
            limiter.checkAllowed(username, ip);
            throw new AssertionError("本该被限流，却放行了");
        } catch (BizException e) {
            return e.getMessage();
        }
    }

    @Test
    @DisplayName("账号维度：失败到阈值后，下一次尝试被拒")
    void accountDimensionBlocksAfterThreshold() {
        failTimes("victim", "10.0.0.1", 3);

        // 换一个 IP 也要被拒 —— 证明拦住它的是账号维度，不是 IP 维度
        assertThatThrownBy(() -> limiter.checkAllowed("victim", "10.0.0.99"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("该账号连续登录失败次数过多");
    }

    @Test
    @DisplayName("被拒时是 10005，且按文档 §1.4 走 HTTP 200 + 业务码")
    void blockedUsesDocumentedCode() {
        failTimes("victim", "10.0.0.1", 3);

        BizException ex = org.junit.jupiter.api.Assertions.assertThrows(BizException.class,
                () -> limiter.checkAllowed("victim", "10.0.0.1"));

        assertThat(ex.getResultCode()).isEqualTo(ResultCode.RATE_LIMITED);
        assertThat(ex.getResultCode().getCode()).isEqualTo(10005);
        assertThat(ex.getResultCode().getHttpStatus())
                .as("文档 §1.4 把 10005 的 HTTP 固定为 200，不改协议层状态")
                .isEqualTo(200);
    }

    @Test
    @DisplayName("两个维度给不同文案：一个说账号被锁，一个说网络被锁")
    void twoDimensionsHaveDistinctMessages() {
        // 账号维度：同一个账号连错 3 次
        failTimes("victim", "10.0.0.1", 3);
        String accountMessage = blockMessage("victim", "10.0.0.9");

        // IP 维度：同一个 IP 用 4 个**不同**账号各错 1 次（每个账号只错 1 次，账号维度远没到）
        FakeClockLimiter fresh = new FakeClockLimiter(properties);
        for (int i = 0; i < 4; i++) {
            fresh.checkAllowed("user" + i, "10.0.0.2");
            fresh.recordFailure("user" + i, "10.0.0.2");
        }
        String ipMessage;
        try {
            fresh.checkAllowed("user9", "10.0.0.2");
            throw new AssertionError("本该被 IP 维度拦下");
        } catch (BizException e) {
            ipMessage = e.getMessage();
        }

        assertThat(accountMessage).contains("该账号");
        assertThat(ipMessage).contains("当前网络");
        assertThat(accountMessage)
                .as("两句话必须不同：否则用户不知道该等多久、也不知道是账号还是网络被锁")
                .isNotEqualTo(ipMessage);
    }

    @Test
    @DisplayName("滑动窗口一过自动解锁，不需要任何人工/定时解锁动作")
    void windowExpiryUnlocksAutomatically() {
        failTimes("victim", "10.0.0.1", 3);
        assertThatThrownBy(() -> limiter.checkAllowed("victim", "10.0.0.1"))
                .isInstanceOf(BizException.class);

        limiter.advanceSeconds(61);

        limiter.checkAllowed("victim", "10.0.0.1");
    }

    @Test
    @DisplayName("提示里的剩余秒数会随等待递减")
    void retryAfterCountsDown() {
        failTimes("victim", "10.0.0.1", 3);
        assertThat(blockMessage("victim", "10.0.0.1")).contains("60 秒后重试");

        limiter.advanceSeconds(30);

        assertThat(blockMessage("victim", "10.0.0.1")).contains("30 秒后重试");
    }

    @Test
    @DisplayName("用户名大小写/首尾空格算同一个账号（库的排序规则本来就是大小写不敏感）")
    void usernameKeyIsNormalized() {
        // 实测：库的排序规则 utf8mb4_0900_ai_ci，WHERE username='ADMIN' 能查到 admin。
        // 若 key 不归一化，攻击者用 admin / Admin / ADMIN 就能把 3 次预算变成 9 次。
        failTimes("Victim", "10.0.0.1", 3);

        assertThatThrownBy(() -> limiter.checkAllowed("victim", "10.0.0.99"))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> limiter.checkAllowed("  VICTIM  ", "10.0.0.98"))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("登录成功清掉该账号的计数，否则会自己把自己锁死")
    void successResetsAccountCounter() {
        failTimes("victim", "10.0.0.1", 2);
        limiter.recordSuccess("victim");

        // 再错 2 次仍然不该被拦：如果 recordSuccess 没生效，此时计数已是 4 > 3
        failTimes("victim", "10.0.0.1", 2);
    }

    @Test
    @DisplayName("登录成功**不**清 IP 维度的计数（否则一个自己的账号就能洗白 IP）")
    void successDoesNotResetIpCounter() {
        // 3 个不同账号各错 1 次，把同一个 IP 攒到 3 次（阈值 4）
        failTimes("a", "10.0.0.5", 1);
        failTimes("b", "10.0.0.5", 1);
        failTimes("c", "10.0.0.5", 1);

        limiter.recordSuccess("a");

        failTimes("d", "10.0.0.5", 1);

        assertThatThrownBy(() -> limiter.checkAllowed("e", "10.0.0.5"))
                .as("IP 已攒够 4 次，换个账号也拦")
                .isInstanceOf(BizException.class)
                .hasMessageContaining("当前网络");
    }

    @Test
    @DisplayName("开关关掉后完全不限流（测试/排障用）")
    void disabledMeansNoLimit() {
        properties.setEnabled(false);

        failTimes("victim", "10.0.0.1", 50);

        assertThat(limiter.trackedKeyCount()).isZero();
    }

    @Test
    @DisplayName("追踪表不会随不同用户名无限增长（内存封顶）")
    void trackedKeysAreBounded() {
        properties.setMaxTrackedKeys(50);

        for (int i = 0; i < 100; i++) {
            limiter.recordFailure("user" + i, "127.0.0.1");
        }
        int afterFirstBurst = limiter.trackedKeyCount();

        for (int i = 100; i < 5000; i++) {
            limiter.recordFailure("user" + i, "127.0.0.1");
        }

        assertThat(afterFirstBurst).isGreaterThan(1).isLessThanOrEqualTo(50);
        assertThat(limiter.trackedKeyCount())
                .as("再灌 4900 个新用户名也不该让表变大")
                .isEqualTo(afterFirstBurst);
    }

    @Test
    @DisplayName("sweep 能清掉再也不会被访问到的过期 key")
    void sweepRemovesExpiredKeys() {
        limiter.recordFailure("a", "1.1.1.1");
        assertThat(limiter.trackedKeyCount()).as("account:a 与 ip:1.1.1.1").isEqualTo(2);

        limiter.advanceSeconds(61);
        limiter.sweep();

        assertThat(limiter.trackedKeyCount())
                .as("add() 里的清理只在同一个 key 再被访问时发生，"
                        + "换一批新用户名后旧 key 就没人碰了，必须靠 sweep 兜底")
                .isZero();
    }
}
