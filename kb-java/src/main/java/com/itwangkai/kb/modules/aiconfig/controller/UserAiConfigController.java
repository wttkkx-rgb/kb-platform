package com.itwangkai.kb.modules.aiconfig.controller;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigSaveReq;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigTestReq;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigTestVO;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigVO;
import com.itwangkai.kb.modules.aiconfig.service.UserAiConfigService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 已退役的个人模型入口。保留旧数据与服务，不允许任何身份通过 HTTP 使用。 */
@org.springframework.security.access.prepost.PreAuthorize("denyAll()")
@RestController
@RequestMapping("/api/user/ai-config")
@RequiredArgsConstructor
public class UserAiConfigController {

    private final UserAiConfigService userAiConfigService;

    /** 读我的配置。从未配置过时返回全空的对象而不是 404 —— 空态是正常态，不是错误。 */
    @GetMapping
    public Result<AiConfigVO> get() {
        return Result.ok(userAiConfigService.get());
    }

    /**
     * 保存我的配置。
     *
     * <p>注意 {@code apiKey} 为空表示**不改**（不是清空），清空走下面的
     * {@code DELETE /api-key}。这条约定写在 {@code AiConfigSaveReq} 的类注释里，前端必须知道。
     */
    @PutMapping
    public Result<Void> save(@Valid @RequestBody AiConfigSaveReq req) {
        userAiConfigService.save(req);
        return Result.ok();
    }

    /**
     * 清空我的 API Key（保留地址与模型选择）。
     *
     * <p>路径用 {@code /api-key} 而不是整个资源，是因为"删掉整份配置"和"只清掉凭据"
     * 是两件事：前者连 baseUrl 都没了，用户下次还得重填地址。
     */
    @DeleteMapping("/api-key")
    public Result<Void> clearApiKey() {
        userAiConfigService.clearApiKey();
        return Result.ok();
    }

    /**
     * 测试连接：真打一次上游 {@code GET /models}，顺便把可用模型列表带回来给前端做下拉。
     *
     * <p>放在 Java 侧做，与 {@code §5.5「Java 不做向量计算、不持有模型」}并不矛盾：
     * 这里**不推理、不算向量、不载模型**，只是拿凭据去问一句"你是谁、能用哪些模型"。
     * 之所以不在前端直接打（那样最省事）：① 会跨域，而且要把 Key 交给浏览器直连第三方；
     * ② 上游可能不返回 CORS 头，浏览器根本读不到响应体；③ 失败信息没法翻译成
     * 统一的业务码。让后端代发一次，Key 只经过一条我们自己控制的链路。
     *
     * <p>失败一律抛业务码：凭据被拒 {@code 40004}、上游没 /models {@code 40005}、
     * 不通或超时 {@code 40002} / {@code 40001}、还没配 {@code 40006}。
     * 所以成功返回的对象里没有 {@code ok} 字段（见 {@code AiConfigTestVO} 的说明）。
     */
    @PostMapping("/test")
    public Result<AiConfigTestVO> test(@Valid @RequestBody(required = false) AiConfigTestReq req) {
        // 请求体可以整个不传（用库里已保存的配置直接测），所以这里要兜一个空对象。
        // 不能省：Spring 对 @RequestBody(required = false) 在"没有 body"时传的就是 null。
        return Result.ok(userAiConfigService.test(req == null ? new AiConfigTestReq() : req));
    }
}
