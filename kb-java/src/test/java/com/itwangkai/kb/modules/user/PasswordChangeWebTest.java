package com.itwangkai.kb.modules.user;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.modules.user.entity.SysUser;
import com.itwangkai.kb.modules.user.mapper.SysUserMapper;
import com.itwangkai.kb.security.JwtTokenProvider;
import com.itwangkai.kb.security.TestHttp;
import com.itwangkai.kb.security.TokenBlacklist;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 改密两个接口的 HTTP 契约（都是新增设计，接口文档 §3.1/§3.2 里没有）。
 *
 * <p>用真容器 + 真过滤器链 + 真方法级鉴权，把「安全层 -> @PreAuthorize -> Service -> 响应体」
 * 整条路径验一遍。{@link SysUserMapper} 换成 mock：{@code selectById} 给什么就是"库里存了什么"，
 * {@code updateById} 用 ArgumentCaptor 抓出来看写进去的到底是明文还是哈希。
 *
 * <p>库走 H2（{@code mpendemo} profile），不依赖本机 MySQL。每个用例用不同的 userId ——
 * {@link TokenBlacklist} 是单例 Bean，跨用例共用一个实例，用同一个 userId 会互相干扰。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("mpdemo")
@DisplayName("改密：自助（验原密码）+ 管理员重置（不许改自己）")
class PasswordChangeWebTest {

    private static final String SELF_URL = "/api/auth/password";
    private static final String OLD_PASSWORD = "OldPass123";
    private static final String NEW_PASSWORD = "NewPass456";

    @Autowired
    private Environment environment;

    @Autowired
    private JwtTokenProvider tokenProvider;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private TokenBlacklist tokenBlacklist;

    @MockitoBean
    private SysUserMapper userMapper;

    private TestHttp http;

    @BeforeEach
    void setUp() {
        http = new TestHttp(environment.getRequiredProperty("local.server.port", Integer.class));
    }

    private String tokenOf(long userId, String... roles) {
        return tokenProvider
                .issue(new LoginUser(userId, "u" + userId, "用户" + userId, 1000L, List.of(roles)))
                .token();
    }

    /** 造一个"库里已有的用户"，密码是 OLD_PASSWORD 的 BCrypt 哈希 */
    private SysUser storedUser(long id) {
        SysUser user = new SysUser();
        user.setId(id);
        user.setUsername("u" + id);
        user.setNickname("用户" + id);
        user.setDeptId(1000L);
        user.setRoles(LoginUser.ROLE_USER);
        user.setStatus(SysUser.STATUS_ENABLED);
        user.setPassword(passwordEncoder.encode(OLD_PASSWORD));
        return user;
    }

    private static String selfBody(String oldPassword, String newPassword) {
        return "{\"oldPassword\":\"" + oldPassword + "\",\"newPassword\":\"" + newPassword + "\"}";
    }

    private static String resetBody(String newPassword) {
        return "{\"newPassword\":\"" + newPassword + "\"}";
    }

    private static String resetUrl(long id) {
        return "/api/users/" + id + "/password";
    }

    @Test
    @DisplayName("未登录不给改密")
    void anonymousRejected() throws Exception {
        assertThat(http.putJson(SELF_URL, selfBody(OLD_PASSWORD, NEW_PASSWORD), null).status())
                .isEqualTo(401);
        assertThat(http.putJson(resetUrl(1L), resetBody(NEW_PASSWORD), null).status())
                .isEqualTo(401);
    }

    @Test
    @DisplayName("原密码错 -> 400/10001，不写库、也不把人踢下线")
    void wrongOldPasswordRejected() throws Exception {
        long uid = 101L;
        when(userMapper.selectById(uid)).thenReturn(storedUser(uid));

        TestHttp.Resp resp = http.putJson(SELF_URL, selfBody("TotallyWrong1", NEW_PASSWORD),
                tokenOf(uid, LoginUser.ROLE_USER));

        assertThat(resp.status())
                .as("必须是 400 而不是 401 —— 前端 http.js 把 401 当登录态失效，会清 token 并把人送回登录页")
                .isEqualTo(400);
        assertThat(resp.body()).contains("\"code\":10001");
        assertThat(resp.body()).contains("原密码不正确");
        // 必须写 any(SysUser.class) 而不是 any()：MyBatis-Plus 3.5.7 起 BaseMapper 多了
        // 一个 updateById(Collection<T>) 重载，裸 any() 两个都匹配，javac 直接报"引用不明确"
        verify(userMapper, never()).updateById(any(SysUser.class));
        assertThat(tokenBlacklist.isUserRevoked(uid)).as("只是敲错密码，不该被踢下线").isFalse();
    }

    @Test
    @DisplayName("新密码与原密码相同 -> 400/10001")
    void samePasswordRejected() throws Exception {
        long uid = 102L;
        when(userMapper.selectById(uid)).thenReturn(storedUser(uid));

        TestHttp.Resp resp = http.putJson(SELF_URL, selfBody(OLD_PASSWORD, OLD_PASSWORD),
                tokenOf(uid, LoginUser.ROLE_USER));

        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body()).contains("新密码不能与原密码相同");
    }

    @Test
    @DisplayName("新密码过短 -> Bean Validation 挡在 Controller 入口")
    void shortNewPasswordRejected() throws Exception {
        // 没进 Service，所以不需要 stub selectById
        TestHttp.Resp resp = http.putJson(SELF_URL, selfBody(OLD_PASSWORD, "123"),
                tokenOf(103L, LoginUser.ROLE_USER));

        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body()).contains("\"code\":10001");
    }

    @Test
    @DisplayName("原密码对 -> 落库的是 BCrypt 哈希，且该用户全部 token 立刻作废")
    void changePasswordStoresHashAndRevokesTokens() throws Exception {
        long uid = 104L;
        when(userMapper.selectById(uid)).thenReturn(storedUser(uid));
        String token = tokenOf(uid, LoginUser.ROLE_USER);

        TestHttp.Resp resp = http.putJson(SELF_URL, selfBody(OLD_PASSWORD, NEW_PASSWORD), token);

        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body()).contains("\"code\":0");

        ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper).updateById(captor.capture());
        String stored = captor.getValue().getPassword();
        assertThat(stored).as("库里绝不能出现明文").isNotEqualTo(NEW_PASSWORD).startsWith("$2");
        assertThat(passwordEncoder.matches(NEW_PASSWORD, stored)).isTrue();

        assertThat(tokenBlacklist.isUserRevoked(uid)).as("改密的语义就是旧凭据一律作废").isTrue();
        assertThat(http.get("/api/auth/me", token).status())
                .as("连本次请求用的这个 token 也失效，调用方必须重新登录").isEqualTo(401);
    }

    @Test
    @DisplayName("管理员重置他人密码 -> 目标用户的 token 全失效")
    void adminCanResetOthers() throws Exception {
        long adminId = 1L;
        long targetId = 200L;
        when(userMapper.selectById(targetId)).thenReturn(storedUser(targetId));
        String targetToken = tokenOf(targetId, LoginUser.ROLE_USER);

        TestHttp.Resp resp = http.putJson(resetUrl(targetId), resetBody(NEW_PASSWORD),
                tokenOf(adminId, LoginUser.ROLE_ADMIN));

        assertThat(resp.status()).isEqualTo(200);
        assertThat(resp.body()).contains("\"code\":0");
        assertThat(tokenBlacklist.isUserRevoked(targetId)).isTrue();
        assertThat(http.get("/api/auth/me", targetToken).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("管理员不能用这个接口改自己（否则偷到 token 就能永久夺号）")
    void adminCannotResetSelf() throws Exception {
        long adminId = 1L;

        TestHttp.Resp resp = http.putJson(resetUrl(adminId), resetBody(NEW_PASSWORD),
                tokenOf(adminId, LoginUser.ROLE_ADMIN));

        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.body()).contains("\"code\":10001");
        assertThat(resp.body()).contains("/api/auth/password");
        assertThat(tokenBlacklist.isUserRevoked(adminId)).as("被拒就不能有任何副作用").isFalse();
    }

    @Test
    @DisplayName("普通用户调管理员重置接口 -> 403（且 @PreAuthorize 先于业务校验生效）")
    void nonAdminCannotReset() throws Exception {
        long uid = 300L;

        // 目标 ID 与登录人 ID 故意设成一样：
        // 若 @PreAuthorize 没生效，会先撞上"不能改自己"的 400；拿到 403 才说明
        // 方法级鉴权真的跑在方法体之前。
        TestHttp.Resp resp = http.putJson(resetUrl(uid), resetBody(NEW_PASSWORD),
                tokenOf(uid, LoginUser.ROLE_USER));

        assertThat(resp.status()).isEqualTo(403);
        assertThat(resp.body()).contains("\"code\":10003");
    }

    @Test
    @DisplayName("重置一个不存在的用户 -> 404/10004")
    void resetUnknownUser() throws Exception {
        TestHttp.Resp resp = http.putJson(resetUrl(999L), resetBody(NEW_PASSWORD),
                tokenOf(1L, LoginUser.ROLE_ADMIN));

        assertThat(resp.status()).isEqualTo(404);
        assertThat(resp.body()).contains("\"code\":10004");
    }
}
