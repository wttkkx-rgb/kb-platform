package com.itwangkai.kb.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ClientIp} 的取值规则。
 *
 * <p>这几条不是"顺手测一下"，是登录限流能否成立的前提：取错了 IP，
 * 要么让攻击者靠伪造头无限换身份，要么让全公司因为一个人爆破被一起锁死。
 */
@DisplayName("客户端 IP 解析：只在回环来源上采信 X-Real-IP")
class ClientIpTest {

    private static MockHttpServletRequest request(String remoteAddr, String realIp) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        if (realIp != null) {
            request.addHeader("X-Real-IP", realIp);
        }
        return request;
    }

    @Test
    @DisplayName("经 nginx 反代：对端是回环，采信 X-Real-IP")
    void trustsHeaderFromLoopback() {
        assertThat(ClientIp.resolve(request("127.0.0.1", "203.0.113.7"))).isEqualTo("203.0.113.7");
        assertThat(ClientIp.resolve(request("::1", "203.0.113.7"))).isEqualTo("203.0.113.7");
        assertThat(ClientIp.resolve(request("0:0:0:0:0:0:0:1", "10.1.2.3"))).isEqualTo("10.1.2.3");
    }

    @Test
    @DisplayName("对外直连：对端不是回环，头里的值一律不采信")
    void ignoresHeaderFromNonLoopback() {
        // 这是最要紧的一条。若采信了，攻击者每次请求带个不同的 X-Real-IP，
        // IP 维度的限流就完全失效（每个"新 IP"都是一个干净的桶）。
        assertThat(ClientIp.resolve(request("203.0.113.99", "1.2.3.4"))).isEqualTo("203.0.113.99");
    }

    @Test
    @DisplayName("头不合规时退回对端地址")
    void fallsBackWhenHeaderIsNotAnAddress() {
        assertThat(ClientIp.resolve(request("127.0.0.1", "这不是IP"))).isEqualTo("127.0.0.1");
        assertThat(ClientIp.resolve(request("127.0.0.1", "  "))).as("空白头").isEqualTo("127.0.0.1");
        assertThat(ClientIp.resolve(request("127.0.0.1", "1.2.3.4\r\nX-Fake: 1")))
                .as("含换行的值可用于伪造日志行，直接丢弃")
                .isEqualTo("127.0.0.1");
        assertThat(ClientIp.resolve(request("127.0.0.1", "9".repeat(200))))
                .as("超长值不采信")
                .isEqualTo("127.0.0.1");
    }

    @Test
    @DisplayName("没带头就用对端地址；连对端都拿不到时给 unknown 而不是 null")
    void defaultsToRemoteAddr() {
        assertThat(ClientIp.resolve(request("127.0.0.1", null))).isEqualTo("127.0.0.1");
        assertThat(ClientIp.resolve(request("192.168.1.30", null))).isEqualTo("192.168.1.30");
        // null 会让上层 Map 的 key 变成 null（ConcurrentHashMap 直接抛 NPE），所以必须兜底
        assertThat(ClientIp.resolve(request(null, null))).isEqualTo("unknown");
    }
}
