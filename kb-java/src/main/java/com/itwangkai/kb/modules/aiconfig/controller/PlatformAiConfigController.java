package com.itwangkai.kb.modules.aiconfig.controller;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.modules.aiconfig.dto.*;
import com.itwangkai.kb.modules.aiconfig.service.PlatformAiConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** 所有员工共用同一模型；配置与探测都属于管理员操作。 */
@RestController
@RequestMapping("/api/admin/ai-config")
@PreAuthorize("hasRole('KB_ADMIN')")
@RequiredArgsConstructor
public class PlatformAiConfigController {
    private final PlatformAiConfigService platformAiConfigService;
    @GetMapping
    public Result<AiConfigVO> get() {
        return Result.ok(platformAiConfigService.get());
    }
    @PutMapping
    public Result<Void> save(@Valid @RequestBody AiConfigSaveReq req) {
        platformAiConfigService.save(req);
        return Result.ok();
    }
    @DeleteMapping("/api-key")
    public Result<Void> clearApiKey() {
        platformAiConfigService.clearApiKey();
        return Result.ok();
    }
    @PostMapping("/test")
    public Result<AiConfigTestVO> test(@Valid @RequestBody(required = false) AiConfigTestReq req) {
        return Result.ok(platformAiConfigService.test(req == null ? new AiConfigTestReq() : req));
    }
}
