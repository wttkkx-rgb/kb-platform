package com.itwangkai.kb.security;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.LoginRateLimitProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 登录限流（进程内滑动窗口）。
 *
 * <p>从两个维度同时判：<b>账号</b>和<b>来源 IP</b>。只用其中一个都挡不住真实攻击：
 * <ul>
 *   <li>只按账号：攻击者拿一份用户名列表横扫，每个账号试一两次，
 *       账号维度永远攒不满，但总尝试次数可以很高。</li>
 *   <li>只按 IP：公司出口 NAT 后面是同一个公网 IP，一个人爆破会把全公司锁死；
 *       而且换个代理 IP 就绕过了。</li>
 * </ul>
 *
 * <p><b>为什么用滑动窗口而不是计数器</b>：固定计数器（"失败 5 次就锁 5 分钟"）
 * 需要一个额外的解锁定时任务，而且实现稍有偏差就会出现"锁永远不解除"的经典 bug ——
 * 只在失败时递增、成功后清零，一旦用户不成功也不再失败，计数就永远留着。
 * 滑动窗口只保留窗口内的失败时间戳，老的自己过期，天然不需要解锁动作。
 *
 * <p><b>不同维度给不同的提示文案</b>（都是 {@code 10005}）：如果两处都返回同一句话，
 * 用户在页面上看到的只有"请求过于频繁"，既不知道该等多久，也不知道是账号被锁还是
 * 整个网络被锁 —— 后者等多久都没用，得换网络。这句话是用户唯一能拿到的线索。
 *
 * <p><b>与文档的偏离</b>：文档 §1.4 标的触发场景是「Redis 限流命中」，这里是单实例内存实现。
 * 多实例部署会变成 N 倍阈值、重启会清零。取舍与后续替换路径见
 * {@link LoginRateLimitProperties} 的类注释。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LoginRateLimiter {

    /** key 前缀，把两个维度放进同一张表，同时让日志/调试时一眼看出是哪一类 */
    private static final String ACCOUNT_PREFIX = "account:";
    private static final String IP_PREFIX = "ip:";

    /** 每处理这么多次检查，顺带清理一遍过期 key。见 {@link #sweep()} */
    private static final long SWEEP_EVERY = 512;

    private final LoginRateLimitProperties properties;

    /** key → 该主体历次失败的时间戳（毫秒，从旧到新）。只在失败时写入。 */
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    private final AtomicLong checks = new AtomicLong();

    /**
     * 当前时间（毫秒）。
     *
     * <p><b>抽成方法是为了让测试能推着时钟走</b>：窗口过期、解锁时间这些行为
     * 如果靠 {@code Thread.sleep} 去验，单个用例就要睡几分钟，实际根本没人会跑。
     * 测试里建一个子类覆写它即可（所以这个方法不能是 private，类也不能是 final）。
     */
    long now() {
        return System.currentTimeMillis();
    }

    /**
     * 判断这次登录请求是否已被限流，命中就抛 {@code 10005}。
     *
     * <p>调用时机是<b>在查库、校验密码之前</b>：限流的意义就是不让爆破请求打到数据库和
     * BCrypt 上（BCrypt 强度 10 大约 50~100ms，无限次调用本身就是一种资源耗尽攻击）。
     *
     * @param username  本次尝试的登录名（可能是不存在的账号，照样计数 —— 见类注释）
     * @param clientIp  {@link ClientIp#resolve} 的结果
     */
    public void checkAllowed(String username, String clientIp) {
        if (!properties.isEnabled()) {
            return;
        }
        sweepIfDue();

        String accountKey = ACCOUNT_PREFIX + normalize(username);
        Long wait = blockedSeconds(accountKey,
                properties.getMaxFailuresPerAccount(), properties.getAccountWindowSeconds());
        if (wait != null) {
            log.warn("登录被限流 维度=账号 username={} 还需等待={}s", username, wait);
            throw new BizException(ResultCode.RATE_LIMITED,
                    "该账号连续登录失败次数过多，请 " + wait + " 秒后重试");
        }

        String ipKey = IP_PREFIX + clientIp;
        wait = blockedSeconds(ipKey,
                properties.getMaxFailuresPerIp(), properties.getIpWindowSeconds());
        if (wait != null) {
            log.warn("登录被限流 维度=IP ip={} 还需等待={}s", clientIp, wait);
            throw new BizException(ResultCode.RATE_LIMITED,
                    "当前网络登录尝试过于频繁，请 " + wait + " 秒后重试");
        }
    }

    /** 记一次登录失败。账号与 IP 两个维度同时记账。 */
    public void recordFailure(String username, String clientIp) {
        if (!properties.isEnabled()) {
            return;
        }
        long now = now();
        add(ACCOUNT_PREFIX + normalize(username), now,
                properties.getAccountWindowSeconds(), properties.getMaxFailuresPerAccount());
        add(IP_PREFIX + clientIp, now,
                properties.getIpWindowSeconds(), properties.getMaxFailuresPerIp());
    }

    /**
     * 登录成功后清掉该账号的失败记录。
     *
     * <p><b>必须清，否则会出现"自己把自己锁死"</b>：用户在窗口内先手滑错 3 次，
     * 再输对密码成功登录；如果不清零，那 3 次还留在窗口里，他下一次再错 2 次
     * 就直接被锁 —— 而他从头到尾只错了 5 次中的 2 次。
     *
     * <p><b>刻意不清 IP 维度的计数</b>：成功登录只证明"这个账号的密码是对的"，
     * 不证明"这个 IP 没问题"。攻击者只要手里有一个自己的合法账号，
     * 就能靠反复登录成功来洗白 IP，然后继续爆破别人的账号。
     */
    public void recordSuccess(String username) {
        if (!properties.isEnabled()) {
            return;
        }
        failures.remove(ACCOUNT_PREFIX + normalize(username));
    }

    /**
     * 账号维度的 key 统一转小写。
     *
     * <p><b>这不是洁癖，是必须的</b>：实测（2026-10-11）库的排序规则是
     * {@code utf8mb4_0900_ai_ci}，{@code WHERE username='ADMIN'} 能查到 {@code admin} ——
     * 用户名的比较本来就是大小写不敏感的。若 key 不转小写，
     * 攻击者用 {@code admin} / {@code Admin} / {@code ADMIN} 变着写法试，
     * 就能把 5 次的预算变成 15 次。
     */
    private static String normalize(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * @return 还需要等多少秒；{@code null} 表示没到阈值，放行
     */
    private Long blockedSeconds(String key, int max, int windowSeconds) {
        Deque<Long> queue = failures.get(key);
        if (queue == null) {
            return null;
        }
        long now = now();
        long cutoff = now - windowSeconds * 1000L;

        // 从队首（最旧）开始丢掉滑出窗口的记录
        Long head;
        while ((head = queue.peekFirst()) != null && head < cutoff) {
            queue.pollFirst();
        }

        if (queue.size() < max) {
            return null;
        }
        Long oldest = queue.peekFirst();
        if (oldest == null) {
            return null;
        }
        long unlockAt = oldest + windowSeconds * 1000L;
        // 向上取整：还剩 0.4 秒也要提示"1 秒"，提示 0 秒会让人立刻重试然后再次被拒
        return Math.max(1L, (unlockAt - now + 999L) / 1000L);
    }

    /**
     * 记一条失败时间戳。
     *
     * @param max 该维度只保留最近的 {@code max} 条。判定只需要"第 max 旧的那一条"，
     *            更早的对结果没有任何影响，留着只是白占内存
     */
    private void add(String key, long timestamp, int windowSeconds, int max) {
        Deque<Long> queue = failures.get(key);
        if (queue == null) {
            if (failures.size() >= properties.getMaxTrackedKeys()) {
                // 见 LoginRateLimitProperties#maxTrackedKeys：宁可少追踪几个新主体，
                // 也不让一张攻击者能无限灌 key 的表把内存拖垮。
                log.warn("登录限流追踪表已达上限 {}，本次不追踪新主体 key 类型={}",
                        properties.getMaxTrackedKeys(), key.substring(0, key.indexOf(':') + 1));
                return;
            }
            queue = failures.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
        }

        long cutoff = timestamp - windowSeconds * 1000L;
        Long head;
        while ((head = queue.peekFirst()) != null && head < cutoff) {
            queue.pollFirst();
        }
        queue.addLast(timestamp);
        while (queue.size() > max) {
            queue.pollFirst();
        }
    }

    private void sweepIfDue() {
        if (checks.incrementAndGet() % SWEEP_EVERY == 0) {
            sweep();
        }
    }

    /**
     * 清掉已经过期的 key。
     *
     * <p>为什么需要它：{@link #add} 里的清理只在<b>同一个 key 再次被访问</b>时发生，
     * 而攻击者发完一轮就换一批新用户名时，那些旧 key 再也不会被碰到，
     * 于是永久留在表里。定期整表扫一遍才是真正给内存封顶的动作。
     *
     * <p>没有用 {@code @Scheduled}：那需要额外引入 {@code @EnableScheduling} 和一个后台线程，
     * 而这个清理动作没有实时性要求，搭在已有的检查调用上（每 {@value #SWEEP_EVERY} 次一次）
     * 就够了 —— 登录失败的频率本来就低。
     */
    void sweep() {
        long now = now();
        long accountCutoff = now - properties.getAccountWindowSeconds() * 1000L;
        long ipCutoff = now - properties.getIpWindowSeconds() * 1000L;

        failures.entrySet().removeIf(entry -> {
            Long newest = entry.getValue().peekLast();
            if (newest == null) {
                return true;
            }
            long cutoff = entry.getKey().startsWith(ACCOUNT_PREFIX) ? accountCutoff : ipCutoff;
            return newest < cutoff;
        });
    }

    /** 当前追踪的主体数量。测试用来验证"表不会无限增长"。 */
    int trackedKeyCount() {
        return failures.size();
    }
}
