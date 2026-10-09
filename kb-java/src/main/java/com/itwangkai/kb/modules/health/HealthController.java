package com.itwangkai.kb.modules.health;

import com.itwangkai.kb.common.result.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 骨架自检接口。
 *
 * <p>作用不是"健康检查"（那个用 actuator 的 {@code /actuator/health}），
 * 而是在项目起步阶段验证三件事已接通：
 * <ol>
 *   <li>Web 层能接收请求并返回</li>
 *   <li>统一返回体 {@link Result} 的序列化正常（code / message / data / traceId 都在）</li>
 *   <li>实际绑定的端口确实是 8081，而不是被宿主的 SERVER__PORT 改写</li>
 * </ol>
 *
 * <p>业务模块建起来之后，这个类可以直接删掉。
 *
 * <p>（2026-10-09）原先这里还挂着一个 {@code /api/health/boom}，作用是手动验证全局异常
 * 处理链路。那等于把测试桩暴露在真实端口上，已删除；该链路改由
 * {@code GlobalExceptionHandlerTest} 在测试里覆盖。
 */
@RestController
@RequestMapping("/api/health")
@RequiredArgsConstructor
public class HealthController {

    private final Environment environment;

    @GetMapping
    public Result<Map<String, Object>> health() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("app", environment.getProperty("spring.application.name"));
        data.put("status", "UP");
        // 实际生效的端口，用来确认端口兜底有没有起作用
        data.put("port", environment.getProperty("local.server.port"));
        data.put("activeProfiles", String.join(",", environment.getActiveProfiles()));
        data.put("serverTime", OffsetDateTime.now().toString());
        return Result.ok(data);
    }
}
