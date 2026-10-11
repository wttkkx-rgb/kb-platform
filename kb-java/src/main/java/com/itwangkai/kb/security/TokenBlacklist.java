package com.itwangkai.kb.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * token 失效名单：让"已签发的 token"提前作废。
 *
 * <p>三个场景需要它（否则 token 一旦签出就只能等它自然过期）：
 * <ol>
 *   <li><b>退出登录</b>（文档 §3.1.2）：拉黑当前 token 的 {@code jti}。</li>
 *   <li><b>禁用用户</b>（文档 §3.2.6）：该用户手上所有 token 立即失效。</li>
 *   <li><b>改了部门或角色</b>（文档 §3.2.5 的提醒）：
 *       <b>这一条容易被忽略</b>。权限过滤用的是 {@code deptId}，而它被写进了 JWT。
 *       如果只改库、不作废旧 token，一个被调离部门的用户在 token 过期前（最长 2 小时）
 *       仍然按<b>旧部门</b>的可见范围检索 —— 改权限没立刻生效，这是实打实的越权窗口。
 *       所以改部门/角色时一并调用 {@link #revokeAllTokensOf}，逼他重新登录。</li>
 * </ol>
 *
 * <p><b>当前是内存实现，有两个必须知道的边界</b>：
 * <ul>
 *   <li><b>只在单实例下成立</b>。多实例部署时，在 A 实例退出登录，B 实例不认，旧 token 仍可用。</li>
 *   <li><b>应用一重启就清空</b>。被作废的 token 在重启后会重新可用，直到自然过期（最长 2 小时）。</li>
 * </ul>
 * 两条都是因为<b>本机没有 Redis</b>（6379 未监听）。文档 §5.1 把这件事规划在
 * {@code infra/redis}，生产实现应当是 {@code SETEX kb:jwt:blacklist:{jti}} 与
 * {@code SET kb:user:revoked:{userId}}。换实现时保持方法签名不变，
 * 调用方（{@link JwtAuthenticationFilter} 与 {@code UserServiceImpl}）一行都不用改。
 *
 * <p>用两个集合而不是一个：{@code jti} 精确到单个 token，{@code revokedUserIds} 精确到整个用户。
 * 按用户拉黑时不需要比较"这个 token 是不是在被拉黑之前签发的"—— 拉黑期间该用户本来就登录不了
 * （登录接口会拒绝），直接整车拉黑更简单也更严。
 */
@Slf4j
@Component
public class TokenBlacklist {

    /** jti → 该 token 的过期时刻（epoch 秒），到点即可清理，不用永久占内存 */
    private final Map<String, Long> revokedJti = new ConcurrentHashMap<>();

    /** 被整体作废的用户 ID（退出登录不涉及、禁用用户/改权限涉及） */
    private final Set<Long> revokedUserIds = ConcurrentHashMap.newKeySet();

    /** 清理阈值：超过这个条数就顺手清一遍已过期的 jti，避免长时间运行后无限增长 */
    private static final int PURGE_THRESHOLD = 10_000;

    /** 退出登录：拉黑这一个 token。 */
    public void revokeJti(String jti, long expireEpochSecond) {
        if (jti == null || jti.isBlank()) {
            return;
        }
        revokedJti.put(jti, expireEpochSecond);
        if (revokedJti.size() > PURGE_THRESHOLD) {
            purgeExpired();
        }
    }

    public boolean isJtiRevoked(String jti) {
        return jti != null && revokedJti.containsKey(jti);
    }

    /**
     * 作废某个用户<b>全部已签发</b>的 token。
     *
     * <p>用于禁用用户，以及修改部门/角色后强制重新登录。
     */
    public void revokeAllTokensOf(Long userId) {
        if (userId != null) {
            revokedUserIds.add(userId);
            log.info("用户 {} 的所有已签发 token 已作废（需重新登录）", userId);
        }
    }

    /**
     * 解除作废。
     *
     * <p>重新启用用户时必须调用，否则他重新登录、拿到新 token，却仍然被这个集合拦下 ——
     * 表现为"账号恢复到启用状态了，但怎么都登不进去"，且日志里只有一句"token 已作废"。
     */
    public void restoreTokens(Long userId) {
        if (userId != null && revokedUserIds.remove(userId)) {
            log.info("用户 {} 的 token 作废状态已解除", userId);
        }
    }

    public boolean isUserRevoked(Long userId) {
        return userId != null && revokedUserIds.contains(userId);
    }

    /** 清掉已自然过期的 jti 记录（它们本来就会被 JWT 自己的 exp 拦下，留着只是浪费内存）。 */
    private void purgeExpired() {
        long now = System.currentTimeMillis() / 1000L;
        int before = revokedJti.size();
        revokedJti.entrySet().removeIf(e -> e.getValue() > 0 && e.getValue() < now);
        log.debug("清理过期 jti 黑名单：{} -> {}", before, revokedJti.size());
    }
}
