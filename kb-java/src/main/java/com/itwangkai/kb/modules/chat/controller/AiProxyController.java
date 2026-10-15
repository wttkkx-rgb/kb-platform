package com.itwangkai.kb.modules.chat.controller;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugReq;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugVO;
import com.itwangkai.kb.modules.chat.service.ChatProxyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 转发接口（{@code /api/ai/**}）。文档 §3.6.5 / §3.6.6。
 *
 * <p><b>前端不直连 Python，全部经这里转发</b>（§1.6「前端直连：禁止」）。
 * 这不是"多一跳"，而是唯一能让鉴权、权限过滤、审计、限流只做一次的位置：
 * 让浏览器自己拿 {@code /ai/retrieve} 的地址，等于把"谁问的"这件事交给前端声明。
 *
 * <p><b>本轮只有 §3.6.6（检索调试）。</b> §3.6.5 的 SSE 问答没实现，也没留占位 ——
 * {@code POST /api/ai/chat} 现在就是 404。一个"接受请求但永远返回空流"的接口
 * 比 404 更难排查（前端会以为连上了、只是模型没说话）。
 */
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class AiProxyController {

    private final ChatProxyService chatProxyService;

    /**
     * 检索调试（§3.6.6）：只检索不生成。
     *
     * <p>权限过滤由 Java 侧强制注入，调用方传什么都不影响 ——
     * {@code kbIds} 越权部分被忽略，{@code deptIds} 根本不由调用方决定。
     * 响应里的 {@code filterSummary} 就是"实际下发了什么"，用于验证隔离是否生效。
     */
    @PostMapping("/retrieve")
    public Result<RetrieveDebugVO> retrieve(@Valid @RequestBody RetrieveDebugReq req) {
        return Result.ok(chatProxyService.retrieve(req));
    }
}
