package com.itwangkai.kb.security;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

/**
 * 解析「这次请求到底来自哪个 IP」，供登录限流的 IP 维度使用。
 *
 * <p><b>为什么不能直接用 {@code request.getRemoteAddr()}</b>：
 * 生产部署是 nginx 反代（文档 §1.1），后端看到的所有连接都来自 nginx，
 * {@code getRemoteAddr()} 恒为 {@code 127.0.0.1}。直接拿它当维度的话，
 * <b>一个人爆破就会把全公司的人一起锁在门外</b>。
 *
 * <p><b>为什么信任 {@code X-Real-IP} 是安全的</b>（三个条件缺一不可）：
 * <ol>
 *   <li>只在对端是<b>本机回环</b>时才读这个头。外网直连 8081 时对端是真实 IP，
 *       头里写什么都不采信 —— 否则攻击者随手加个 {@code X-Real-IP: 1.2.3.4}
 *       就能无限换身份，IP 维度直接失效。</li>
 *   <li>nginx 侧用 {@code proxy_set_header X-Real-IP $remote_addr;} 写这个头，
 *       语义是<b>替换</b>而不是追加，所以客户端伪造的值会被覆盖掉。
 *       这也是为什么不用 {@code X-Forwarded-For}：{@code $proxy_add_x_forwarded_for}
 *       会把客户端传来的值<b>拼在前面</b>，最左边那一项正是攻击者可控的部分。</li>
 *   <li>值必须长得像个 IP 字面量才用（见 {@link #looksLikeIp}），否则退回 remoteAddr。
 *       不用 {@code InetAddress.getByName} 校验 —— 它会为了可疑的字符串发起 DNS 查询，
 *       等于给攻击者一个可触发的阻塞点。</li>
 * </ol>
 *
 * <p>另一个已知边界：走 Vite 开发代理（5173 → 8081）时，
 * {@code http-proxy} 不会设置 {@code X-Real-IP}，所以开发态下所有请求都算 {@code 127.0.0.1}。
 * 开发环境本来就是单人使用，可以接受；也正因为如此，
 * {@code tools/verify} 里的脚本都直连 8081 或者经 nginx。
 */
@Slf4j
public final class ClientIp {

    /** 与 {@code nginx/conf/conf.d/kb.conf} 里 {@code proxy_set_header} 的头名保持一致 */
    private static final String REAL_IP_HEADER = "X-Real-IP";

    /** IPv6 最长 45 字符（含 IPv4-mapped 写法），再留一点余量给 zone id */
    private static final int MAX_IP_LENGTH = 64;

    private ClientIp() {
    }

    /**
     * @return 用于限流的客户端标识。正常情况返回 IP 字面量；
     *         连 remoteAddr 都是 null 时返回 {@code "unknown"}（Servlet 规范里不该发生，
     *         但返回 null 会让上游的 map key 变成 null，宁可给个兜底字符串）
     */
    public static String resolve(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        String header = request.getHeader(REAL_IP_HEADER);

        if (header != null && !header.isBlank()) {
            if (!isLoopback(remote)) {
                // 外网直连：头一律不采信。记 debug 而不是 warn —— 正常浏览器不带这个头，
                // 带了的多半是有意的，记 warn 会让日志被扫描流量刷满。
                log.debug("非回环来源 {} 带了 {}，忽略", remote, REAL_IP_HEADER);
            } else {
                String candidate = header.trim();
                if (looksLikeIp(candidate)) {
                    return candidate;
                }
                // 只记长度不记原值：这个值来自外部，可能含换行等用于伪造日志行的字符
                log.warn("{} 头格式不合规（长度={}），退回使用对端地址", REAL_IP_HEADER, candidate.length());
            }
        }

        return remote == null || remote.isBlank() ? "unknown" : remote;
    }

    private static boolean isLoopback(String address) {
        return "127.0.0.1".equals(address)
                || "::1".equals(address)
                || "0:0:0:0:0:0:0:1".equals(address)
                // IPv4-mapped 写法，Tomcat 在双栈监听时会给出这种形式
                || (address != null && address.startsWith("127."));
    }

    /**
     * 只做字符集与长度检查，不做真正的 IP 解析。
     *
     * <p>合法字符就是十进制数字、十六进制字母（IPv6）、{@code . : %}。
     * 这个检查的目的不是"证明它是合法 IP"，而是"排除掉明显不是 IP 的输入"
     * （中文、空格、换行、超长串）—— 非法输入会被当作限流维度 key，
     * 那些字符留在 key 里既没有意义，也让 key 的体积不可控。
     */
    private static boolean looksLikeIp(String value) {
        if (value.isEmpty() || value.length() > MAX_IP_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F')
                    || c == '.' || c == ':' || c == '%';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
