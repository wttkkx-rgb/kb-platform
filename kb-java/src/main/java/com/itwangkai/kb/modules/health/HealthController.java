package com.itwangkai.kb.modules.health;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.result.ResultCode;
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

    /**
     * 故意抛一个业务异常，用来验证全局异常处理链路。
     *
     * <p>期望结果：HTTP 404 + {@code {"code":10004,"message":"...","data":null}}。
     * 如果返回的是 HTTP 500 + code 99999，说明 GlobalExceptionHandler 没生效。
     */
    @GetMapping("/boom")
    public Result<Void> boom() {
        throw new BizException(ResultCode.NOT_FOUND, "这是用于验证全局异常处理的示例异常");
    }
}
