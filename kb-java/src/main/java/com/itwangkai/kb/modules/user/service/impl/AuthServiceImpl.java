package com.itwangkai.kb.modules.user.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import com.itwangkai.kb.modules.user.convert.UserConverter;
import com.itwangkai.kb.modules.user.dto.ChangePasswordReq;
import com.itwangkai.kb.modules.user.dto.LoginReq;
import com.itwangkai.kb.modules.user.dto.LoginVO;
import com.itwangkai.kb.modules.user.dto.MeVO;
import com.itwangkai.kb.modules.user.entity.SysUser;
import com.itwangkai.kb.modules.user.mapper.SysUserMapper;
import com.itwangkai.kb.modules.user.service.AuthService;
import com.itwangkai.kb.modules.user.service.DeptService;
import com.itwangkai.kb.security.JwtTokenProvider;
import com.itwangkai.kb.security.LoginRateLimiter;
import com.itwangkai.kb.security.TokenBlacklist;
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 认证服务实现。
 *
 * <p>有一处刻意的取舍值得说明：<b>登录失败时，三种情况返回完全相同的提示。</b>
 * 用户不存在、密码错误、账号被停用 —— 都返回 {@code 10002 用户名或密码错误}。
 *
 * <p>这样做会牺牲一点提示友好度（被停用的用户看到的是"密码错误"，可能反复试），
 * 换来的是<b>挡住账号枚举</b>：如果"用户不存在"和"密码错误"提示不同，
 * 攻击者可以拿一份常见用户名表逐个试，先把存在的账号筛出来，再针对性爆破。
 * 文档 §3.1.1 也明确写了"不区分提示，防账号枚举"，这里是照做。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    /** 登录失败统一提示。不要改成更具体的文案，理由见类注释 */
    private static final String LOGIN_FAILED_MESSAGE = "用户名或密码错误";

    private final SysUserMapper userMapper;
    private final DeptService deptService;
    private final KbPermissionService kbPermissionService;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider tokenProvider;
    private final TokenBlacklist tokenBlacklist;
    private final LoginRateLimiter loginRateLimiter;

    @Override
    public LoginVO login(LoginReq req, String clientIp) {
        String username = req.getUsername().trim();

        // 限流放在**查库之前**，不是查完之后。
        // 两个理由：一是爆破请求不该有机会打到数据库；二是密码错的时候 BCrypt 要算
        // 50~100ms（强度 10），无限次调用本身就是一条资源耗尽路径。
        loginRateLimiter.checkAllowed(username, clientIp);

        SysUser user = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, username));

        boolean credentialOk = user != null
                && user.getPassword() != null
                && passwordEncoder.matches(req.getPassword(), user.getPassword());
        boolean enabled = user != null
                && user.getStatus() != null
                && user.getStatus() == SysUser.STATUS_ENABLED;

        if (!credentialOk || !enabled) {
            // 记账用未 trim 小写的原始 username 也行，LoginRateLimiter 内部会归一化；
            // 传 trim 后的值只是为了让日志里的用户名干净一些。
            loginRateLimiter.recordFailure(username, clientIp);

            // 日志里能区分（便于排查"为什么这个账号登不上"），但响应体里不区分
            log.info("登录失败 username={} 原因={}", username,
                    user == null ? "账号不存在" : (!credentialOk ? "密码错误" : "账号已停用"));
            throw new BizException(ResultCode.UNAUTHORIZED, LOGIN_FAILED_MESSAGE);
        }

        JwtTokenProvider.IssuedToken issued = tokenProvider.issue(toLoginUser(user));

        // 登录成功即解除作废标记。
        // 场景：管理员改了该用户的部门 → 旧 token 被作废 → 用户重新登录 →
        // 如果不解除，这次新拿到的 token 也会被同一个标记拦下，表现为"怎么都登不进去"。
        tokenBlacklist.restoreTokens(user.getId());

        // 同时清掉该账号的失败计数：窗口内先错 3 次再输对，那 3 次必须作废，
        // 否则用户下一次再错 2 次就会被锁 —— 而他实际只错了 2 次。
        loginRateLimiter.recordSuccess(username);

        String deptName = deptService.idToName().get(user.getDeptId());
        log.info("登录成功 userId={} username={} deptId={} roles={}",
                user.getId(), user.getUsername(), user.getDeptId(), user.getRoles());
        return new LoginVO(issued.token(), issued.expiresInSeconds(), UserConverter.toVO(user, deptName));
    }

    /**
     * 退出登录。
     *
     * <p><b>这个方法要做到"永远返回成功"</b>，所以它同时处理三种输入：
     * 合法 token（拉黑 jti）、已过期/已损坏的 token、压根没带 token —— 后两种记 debug 后直接返回。
     * 目的（让这个 token 不再可用）本来就已经达成，没有理由报错。
     *
     * <p><b>前提：{@code /api/auth/logout} 必须在 SecurityConfig 里是 permitAll。</b>
     * 如果哪天有人把它改回 {@code authenticated()}，幂等就破了 —— 因为
     * {@code JwtAuthenticationFilter} 会在请求进入 controller 之前，
     * 把"token 已被拉黑"的请求拦成 401（实测：连点两次退出，第二次 401），
     * 这段代码一句都不会执行。这正是 2026-10-11 修掉的那个问题。
     */
    @Override
    public void logout(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) {
            return;
        }
        try {
            JwtTokenProvider.ParsedToken parsed = tokenProvider.parse(bearerToken);
            tokenBlacklist.revokeJti(parsed.jti(), parsed.expireEpochSecond());
            log.info("退出登录 userId={} jti={}", parsed.user().id(), parsed.jti());
        } catch (JwtException | IllegalArgumentException e) {
            // token 已过期/已损坏：目的（让它不能用）本来就达成了，不算失败。
            log.debug("退出登录时 token 无法解析，视为已失效：{}", e.getClass().getSimpleName());
        }
    }

    @Override
    public MeVO me() {
        LoginUser tokenUser = UserContext.require();

        // 这里刻意**重新查库**而不是直接用 token 里的信息：
        // token 是签发那一刻的快照，而本接口的语义是"我现在是谁、我能看什么"。
        // 角色/部门变更后我们会作废旧 token，所以正常情况下两者一致；
        // 但重新查库能让"改完之后立刻调 me"也返回最新值，不会出现一个请求内两种答案。
        SysUser user = userMapper.selectById(tokenUser.id());
        if (user == null) {
            throw new BizException(ResultCode.UNAUTHORIZED, "账号不存在或已被停用，请重新登录");
        }

        LoginUser current = toLoginUser(user);
        List<String> accessibleKbIds = kbPermissionService.accessibleKbIds(current).stream()
                .map(String::valueOf)
                .toList();

        Map<Long, String> deptNames = deptService.idToName();
        return new MeVO(
                UserConverter.str(user.getId()),
                user.getUsername(),
                user.getNickname(),
                UserConverter.str(user.getDeptId()),
                deptNames.get(user.getDeptId()),
                UserConverter.splitRoles(user.getRoles()),
                accessibleKbIds);
    }

    private static LoginUser toLoginUser(SysUser user) {
        return new LoginUser(user.getId(), user.getUsername(), user.getNickname(),
                user.getDeptId(), UserConverter.splitRoles(user.getRoles()));
    }

    /**
     * 自助改密。三个决定都要说清楚：
     *
     * <p><b>1) 校验失败返回 10001/HTTP 400，不是 10002/HTTP 401。</b>
     * {@code 10002} 的 HTTP 状态是 401，而前端 {@code http.js} 把 401 当成"登录态失效"，
     * 会清掉 token 并把用户送回登录页 —— 他只是原密码敲错一个字，却被直接踢出去，
     * 还不知道发生了什么。这里根本不是认证失效，是入参不对。
     *
     * <p><b>2) 原密码必须提供。</b> 只靠"有 token"就允许改密码的话，token 一旦泄漏，
     * 后果会从"攻击者能读到数据"升级成"账号被永久夺走" —— 因为新密码一改，
     * 真正的主人再也进不来了。
     *
     * <p><b>3) 成功后作废该用户全部 token，包括本次这个。</b> 改密码的语义就是
     * "之前发出去的凭据一律作废"；把"当前这个"排除在外，等于留一个来源说不清的例外。
     * 代价是调用方拿到 200 之后必须重新登录 —— 前端要照这个语义做提示。
     *
     * <p><b>没有加 {@code @Transactional}</b>：这里只有一条 UPDATE，本身原子；
     * 而 {@link TokenBlacklist} 是内存结构，不参与数据库事务 ——
     * 加上注解会给人一种"回滚能把 token 恢复回来"的错觉，那是假的。
     */
    @Override
    public void changePassword(ChangePasswordReq req) {
        LoginUser current = UserContext.require();
        SysUser user = userMapper.selectById(current.id());
        if (user == null) {
            throw new BizException(ResultCode.UNAUTHORIZED, "账号不存在或已被停用，请重新登录");
        }

        // 老密码字段可能为空（历史数据），matches 遇到空 encodedPassword 会抛
        // IllegalArgumentException，先挡一下，让它走正常的 10001 分支
        if (user.getPassword() == null
                || !passwordEncoder.matches(req.getOldPassword(), user.getPassword())) {
            log.info("自助改密失败 id={} username={} 原因=原密码不正确", user.getId(), user.getUsername());
            throw new BizException(ResultCode.PARAM_INVALID, "原密码不正确");
        }
        if (req.getNewPassword().equals(req.getOldPassword())) {
            throw new BizException(ResultCode.PARAM_INVALID, "新密码不能与原密码相同");
        }

        user.setPassword(passwordEncoder.encode(req.getNewPassword()));
        userMapper.updateById(user);
        tokenBlacklist.revokeAllTokensOf(user.getId());

        log.info("自助改密成功 id={} username={}，已作废该用户全部 token（含本次这个），需重新登录",
                user.getId(), user.getUsername());
    }
}
