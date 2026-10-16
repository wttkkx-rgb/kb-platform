package com.itwangkai.kb.modules.chat.controller;

import com.itwangkai.kb.common.exception.GlobalExceptionHandler;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.modules.chat.dto.ChatReq;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugReq;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugVO;
import com.itwangkai.kb.modules.chat.service.ChatProxyService;
import com.itwangkai.kb.modules.chat.service.ChatStreamService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * AI 转发接口（{@code /api/ai/**}）。文档 §3.6.5 / §3.6.6。
 *
 * <p><b>前端不直连 Python，全部经这里转发</b>（§1.6「前端直连：禁止」）。
 * 这不是"多一跳"，而是唯一能让鉴权、权限过滤、审计、限流只做一次的位置：
 * 让浏览器自己拿 {@code /ai/retrieve} 的地址，等于把"谁问的"这件事交给前端声明。
 *
 * <p><b>两个接口都在这里</b>：§3.6.6（检索调试，返回 JSON）与 §3.6.5（SSE 问答，返回事件流）。
 * 它们的响应形态完全不同，但"前端不直连 Python"这条规矩对两者一样 ——
 * 所以放在同一个 {@code /api/ai} 下，前端只需要记住一个前缀。
 */
@Slf4j
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class AiProxyController {

    private final ChatProxyService chatProxyService;
    private final ChatStreamService chatStreamService;

    /** 复用它那份"异常 → 码 + 文案"的映射，免得这里再写一套（两套迟早会不一致） */
    private final GlobalExceptionHandler globalExceptionHandler;

    private final ObjectMapper objectMapper;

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

    /**
     * RAG 问答（§3.6.5）：SSE 流式。
     *
     * <p><b>返回 {@code void} 是刻意的</b>：响应体由 Service 往 {@code HttpServletResponse}
     * 里写（一条可能长达数分钟的流），交给 Spring 的消息转换器既没必要也不可能
     * —— 它得先把整个响应体准备好。
     *
     * <p><b>状态码与 SSE 响应头不在这里设</b>：那几个头就是"开流"这个动作本身，
     * 而只有 Service 知道什么时候真的开始写（校验 / 会话 / 可见范围都过了）。
     * 提前设会让后续异常无法渲染成 JSON（见 {@link #chatFailure}）。
     *
     * <p><b>不加 {@code produces = text/event-stream}</b>：那会让没带
     * {@code Accept: text/event-stream} 的客户端直接吃 406，而这个头是可选的习惯写法，
     * 不是这个接口的前提。少一个前置条件少一类"明明能用却 406"。
     */
    @PostMapping("/chat")
    public void chat(@Valid @RequestBody ChatReq req, HttpServletResponse response) {
        chatStreamService.chat(req, response);
    }

    /**
     * 本 Controller 的失败出口：<b>自己把 JSON 写出去，不走 Spring 的内容协商</b>。
     *
     * <p><b>为什么不能用全局那份 {@code @RestControllerAdvice}</b>（真机实测的坑，2026-10-16）：
     * {@code @ExceptionHandler} 的返回值要经过内容协商 —— Spring 会**按客户端的 {@code Accept} 头
     * 挑消息转换器**。而 {@code /api/ai/chat} 的客户端按 §3.6.5 的原文会带
     * {@code Accept: text/event-stream}，于是 Spring 找不到"把 {@code Result} 写成事件流"的转换器，
     * 抛 {@code HttpMediaTypeNotAcceptableException}，最后落到容器的默认错误页：
     *
     * <pre>
     *   WARN GlobalExceptionHandler : 业务异常 code=10004 message=会话不存在：989999     ← 映射是对的
     *   WARN ... HttpMediaTypeNotAcceptableException: No acceptable representation   ← 但写不出去
     *   → 客户端拿到 500 + 一张 HTML 错误页（响应体里连 code 都没有）
     * </pre>
     *
     * <p>所以这里显式落下 {@code Content-Type: application/json} 并直接写响应体。
     * 代价是一个 HTTP 语义上的小让步：即使客户端声明"只接受事件流"，失败时也返回 JSON ——
     * 但一个<b>读不懂的 406 空壳</b>比一个"Content-Type 不匹配 Accept"的 JSON 没用得多，
     * 而且这个接口的成功/失败本来就是两种形态，客户端必须都能接（前端用 {@code fetch} 读流，
     * 失败分支本来就要 {@code resp.json()}）。
     *
     * <p>映射逻辑不在这里重复实现：调 {@link GlobalExceptionHandler#render}，
     * 保证与其它接口用的是同一份码表与文案。
     *
     * <p>它同时覆盖 {@code /api/ai/retrieve}（同一个 Controller），副作用是那个接口也不再
     * 因 {@code Accept} 而 406 —— 对 JSON 接口来说这是纯粹的改善。
     */
    @ExceptionHandler(Exception.class)
    public void chatFailure(Exception e, HttpServletResponse response) {
        if (response.isCommitted()) {
            // 流已经开始写了（例如前端中途断开导致写失败）。此刻状态码已经发出去了，
            // 什么都改不了 —— 只能留一条日志。这正是"开流之后失败只能用流内事件表达"的必然结果。
            log.warn("问答已经开流，失败无法再写成 JSON：{}", e.toString());
            return;
        }
        ResponseEntity<Result<Void>> rendered = globalExceptionHandler.render(e);
        try {
            response.setStatus(rendered.getStatusCode().value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(objectMapper.writeValueAsString(rendered.getBody()));
            response.flushBuffer();
        } catch (IOException | RuntimeException writeFailure) {
            // 写失败响应时又失败（客户端断了、或序列化炸了）。没有第三种办法，记日志走人
            log.warn("写问答的失败响应时又失败了：{}", writeFailure.toString());
        }
    }
}
