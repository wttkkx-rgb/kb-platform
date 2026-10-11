package com.itwangkai.kb.security;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.config.properties.JwtProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * JWT 的签发与解析。全项目<b>唯一</b>碰 JWT 的地方。
 *
 * <p>选型说明：用 jjwt 而非手写。
 * JWT 是 {@code base64url(header).base64url(payload).base64url(HMAC)} 三段拼接，
 * 手写"能跑"，但很容易掉进三个坑：① 不校验 {@code alg}，被 {@code alg:none} 绕过签名；
 * ② 用 {@code String.equals} 比对签名（非常量时间，理论上可侧信道）；
 * ③ 忘记校验 {@code exp}/{@code iss}。这些交给成熟库更稳妥。
 *
 * <p>几个刻意的决定：
 * <ul>
 *   <li><b>签名密钥在启动时校验长度</b>：短于 32 字节直接抛异常拒绝启动，
 *       而不是降级到弱密钥悄悄跑起来。</li>
 *   <li><b>解析时强制校验 iss</b>：否则别的服务用同一套密钥签的 token 也能过。</li>
 *   <li><b>每次签发都带唯一 jti</b>：退出登录时把它拉黑（见 {@link TokenBlacklist}）。
 *       没有 jti 就只能等 token 自然过期，用户"点了退出还登录着"。</li>
 *   <li>角色以数组 claim 存，不用逗号拼字符串 —— 免得以后角色码里出现分隔符。
 *       数据库里存的是逗号分隔串，转换在 {@code UserConverter} 里做，两者互不影响。</li>
 * </ul>
 */
@Slf4j
@Component
public class JwtTokenProvider {

    /** HS256 最短密钥长度（字节）。256 bit / 8 = 32 */
    private static final int MIN_SECRET_BYTES = 32;

    /**
     * {@code application-dev.yml} 里那个公开的开发默认密钥。
     *
     * <p>它必须与仓库里提交的值<b>完全一致</b>，改动时两边一起改。用来在启动时识别
     * "忘了覆盖默认密钥"这件事（见 {@link #buildKey}）。
     */
    private static final String DEV_DEFAULT_SECRET =
            "kb-platform-dev-only-secret-please-replace-0123456789abcdef";

    private static final String CLAIM_USERNAME = "username";
    private static final String CLAIM_NICKNAME = "nickname";
    private static final String CLAIM_DEPT_ID = "deptId";
    private static final String CLAIM_ROLES = "roles";

    private final JwtProperties properties;
    private final SecretKey key;

    public JwtTokenProvider(JwtProperties properties) {
        this.properties = properties;
        this.key = buildKey(properties.getSecret());
    }

    /**
     * 校验并构造签名密钥。密钥不合法就<b>启动失败</b>，不要静默降级。
     */
    private static SecretKey buildKey(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "未配置 kb.jwt.secret。开发环境在 application-dev.yml 里配，"
                            + "本地敏感配置在 application-local.yml 里配（模板见 application-local.yml.example），"
                            + "或在启动前设环境变量 KB__JWT__SECRET");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "kb.jwt.secret 太短：当前 " + bytes.length + " 字节，HS256 要求至少 "
                            + MIN_SECRET_BYTES + " 字节（按 UTF-8 字节数算，不是字符数）");
        }
        warnIfUsingDevDefault(secret);
        return Keys.hmacShaKeyFor(bytes);
    }

    /**
     * 还用着仓库里的公开默认密钥时，把风险喊出来。
     *
     * <p>为什么要有这个告警：{@code application-dev.yml} 是<b>提交进仓库</b>的，
     * 所以那个密钥是公开的。将来真部署时若忘了覆盖，应用会一切正常地跑起来 ——
     * 日志干净、接口全通 —— 但任何人都能用这个公开密钥签出合法 token，
     * <b>鉴权等于形同虚设，而且没有任何迹象</b>。这是最危险的那类问题：不是"会报错"，
     * 而是"看起来对"。
     *
     * <p>这里只告警不拒绝启动：本地开发必须要能一键跑起来，拒绝启动会逼所有人配环境变量。
     * 但至少让"忘了覆盖"在启动日志里留下痕迹。
     */
    private static void warnIfUsingDevDefault(String secret) {
        if (DEV_DEFAULT_SECRET.equals(secret)) {
            log.warn("kb.jwt.secret 仍是仓库里的开发默认值 —— 该值已公开，任何人都能据此伪造 token。"
                    + "任何对外可访问的环境都必须覆盖它：设环境变量 KB__JWT__SECRET，"
                    + "或写进不进仓库的 application-local.yml。");
        }
    }

    /** 签发的产物：token 原文 + 唯一 id + 有效期（秒）。 */
    public record IssuedToken(String token, String jti, long expiresInSeconds) {
    }

    /**
     * 签发 token。
     *
     * <p>只放"权限判定必需"的字段（deptId、roles）。<b>不要把密码、部门名、知识库列表塞进来</b>：
     * token 是明文的（只签名不加密），任何人都能 base64 解出来看；而且塞得越多，
     * 改了数据之后 token 里的旧值就越容易变成"看不见的脏数据"。
     */
    public IssuedToken issue(LoginUser user) {
        Instant now = Instant.now();
        Instant exp = now.plusSeconds(properties.getExpireSeconds());
        String jti = UUID.randomUUID().toString().replace("-", "");

        String token = Jwts.builder()
                .id(jti)
                .subject(String.valueOf(user.id()))
                .issuer(properties.getIssuer())
                .issuedAt(Date.from(now))
                .expiration(Date.from(exp))
                .claim(CLAIM_USERNAME, user.username())
                .claim(CLAIM_NICKNAME, user.nickname())
                .claim(CLAIM_DEPT_ID, user.deptId())
                .claim(CLAIM_ROLES, user.roles())
                .signWith(key)   // 0.12 起按密钥长度自动选算法，256bit 的 key 即 HS256
                .compact();

        return new IssuedToken(token, jti, properties.getExpireSeconds());
    }

    /**
     * 解析结果。除了登录人本身，还带上 jti / iat / exp ——
     * 退出登录要按 jti 拉黑，禁用用户要按 iat 判断"这个 token 是不是在该用户被禁用之前签发的"。
     *
     * <p>把它一次全解析出来，而不是提供三个各自解析一遍的方法：
     * 每多解析一次就多一次签名校验，而且三处逻辑一旦不同步就会出怪问题。
     *
     * @param user                 登录人
     * @param jti                  token 唯一 id
     * @param issuedAtEpochSecond  签发时刻（epoch 秒）
     * @param expireEpochSecond    过期时刻（epoch 秒）
     */
    public record ParsedToken(LoginUser user, String jti,
                              long issuedAtEpochSecond, long expireEpochSecond) {
    }

    /**
     * 解析并校验 token。
     *
     * <p>过期、签名错、格式错、iss 不符，都会抛 {@link JwtException} 的子类。
     * 调用方（过滤器）不应把它们当作系统故障，而应视为"未登录"。
     *
     * @throws JwtException token 不可信
     */
    public ParsedToken parse(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .requireIssuer(properties.getIssuer())
                .build()
                .parseSignedClaims(token)
                .getPayload();

        Long userId = Long.valueOf(claims.getSubject());
        Number deptIdClaim = claims.get(CLAIM_DEPT_ID, Number.class);
        Long deptId = deptIdClaim == null ? null : deptIdClaim.longValue();

        // roles 在 JSON 里是数组，gson 反序列化后是 List<?>，逐个转成 String
        List<String> roles = List.of();
        Object rawRoles = claims.get(CLAIM_ROLES);
        if (rawRoles instanceof List<?> list) {
            roles = list.stream().map(String::valueOf).toList();
        }

        LoginUser user = new LoginUser(userId, claims.get(CLAIM_USERNAME, String.class),
                claims.get(CLAIM_NICKNAME, String.class), deptId, roles);

        Date issuedAt = claims.getIssuedAt();
        Date expiration = claims.getExpiration();
        return new ParsedToken(user, claims.getId(),
                issuedAt == null ? 0L : issuedAt.toInstant().getEpochSecond(),
                expiration == null ? 0L : expiration.toInstant().getEpochSecond());
    }
}
