package com.itwangkai.kb.modules.aiconfig.policy;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.config.properties.AiProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 用户不能扩展服务器的出站访问面：仅管理员预先批准的完整模型根地址可用。
 * 不做用户域名的 DNS 探测；受信任域名和本地服务由管理员负责，避免 DNS 校验与连接间的竞态。
 */
@Component
public class AiEndpointPolicy {
    private final Set<String> allowed;

    public AiEndpointPolicy(AiProperties properties) {
        try {
            allowed = properties.getAllowedModelBaseUrls().stream()
                    .map(AiEndpointPolicy::canonicalize).collect(Collectors.toUnmodifiableSet());
        } catch (RuntimeException e) {
            throw new IllegalStateException("kb.ai.allowed-model-base-urls 必须是无凭据、查询串、片段的规范 HTTP(S) 根地址", e);
        }
    }

    public String normalizeAndValidate(String raw) {
        String value;
        try {
            value = canonicalize(raw);
        } catch (RuntimeException e) {
            throw rejected();
        }
        if (!allowed.contains(value)) {
            throw rejected();
        }
        return value;
    }

    private static String canonicalize(String raw) {
        if (raw == null) throw new IllegalArgumentException();
        String value = raw.trim();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        URI uri = URI.create(value);
        // 不接受客户端间可能解释不同的编码路径、点路径、反斜杠或非 ASCII 表示。
        if (value.length() > 255 || !value.chars().allMatch(c -> c >= 33 && c <= 126)
                || value.contains("%") || value.contains("\\")
                || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !uri.normalize().equals(uri) || uri.getRawPath().contains("//")
                || uri.getPort() == 0 || uri.getPort() > 65535
                || !uri.getRawAuthority().equals(uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort()))) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    private static BizException rejected() {
        return new BizException(ResultCode.PARAM_INVALID,
                "模型 API 地址未获管理员批准，请使用已批准的地址或联系管理员配置白名单");
    }
}
