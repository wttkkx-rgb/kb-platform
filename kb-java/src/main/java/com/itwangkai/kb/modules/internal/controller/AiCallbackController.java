package com.itwangkai.kb.modules.internal.controller;

import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.modules.doc.dto.IngestCallbackReq;
import com.itwangkai.kb.modules.doc.dto.IngestCallbackVO;
import com.itwangkai.kb.modules.doc.service.DocIngestService;
import com.itwangkai.kb.modules.internal.dto.RetrievalLogReq;
import com.itwangkai.kb.modules.internal.service.RetrievalLogService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 内部回调入口（文档 §3.7.1、§3.7.2），调用方是 Python 的 {@code kb-ai}。
 *
 * <p><b>鉴权不在这里。</b>类上和方法上都没有 {@code @PreAuthorize}，
 * 也<b>不要</b>加 —— 这条路径的调用方是没有身份的进程，方法级鉴权需要
 * {@code SecurityContext} 里有人，套上来只会得到一个永远拒绝的接口。
 * 真正的闸门是 {@code security/InternalTokenFilter}（请求头 {@code X-Internal-Token}，
 * 常量时间比较，密钥缺失/过短直接启动失败），它在过滤器链上，进不了 MVC 的写法绕不过去。
 * 网关侧另有 {@code nginx} 把 {@code ^~ /internal/} 打成 404（§1.1）。
 *
 * <p><b>响应体一律是统一返回体</b>（{@code code/message/data/traceId}），与 {@code /api/**} 同构。
 * §3.7.1 写的是「响应 {@code data}：{@code {"accepted": true}}」，那句话里的
 * {@code data} 就表明它指的是统一返回体的 {@code data} 字段；§1.3 只写了"所有 {@code /api/**}
 * 响应"是这个结构，这里主动对齐，免得 Python 侧要维护两套解析。这条口径记在待定项 ⑥。
 *
 * <p><b>前端永远不许调这个路径。</b> 被闸门拒绝时返回的是 401 + 10002，
 * 而前端 {@code api/http.js} 把 401 当"登录态失效"、会清 token 并跳回登录页 ——
 * 一个内部接口的报错会把人踢出去。它只走 {@code /api/**}。
 */
@RestController
@RequestMapping("/internal/ai/callback")
@RequiredArgsConstructor
public class AiCallbackController {

    private final DocIngestService docIngestService;

    private final RetrievalLogService retrievalLogService;

    /**
     * 解析/向量化进度回调（§3.7.1）。驱动 {@code kb_doc} 的状态机流转。
     *
     * <p>业务规则全在 {@link DocIngestService#apply}：版本判据、幂等、状态机、
     * 并发下的条件更新。Controller 只做参数校验与组装。
     */
    @PostMapping("/ingest")
    public Result<IngestCallbackVO> ingest(@Valid @RequestBody IngestCallbackReq req) {
        return Result.ok(docIngestService.apply(req));
    }

    /**
     * 检索日志上报（§3.7.2）。落库后供 {@code /api/kb/stats} 与 {@code topQueries} 聚合。
     *
     * <p>返回空 {@code data}：文档没定义这个接口的响应体，Python 只看 {@code code}。
     * 不回 ID 是有意的 —— 回一个 ID 会让人以为需要拿它做后续动作，而这条日志写完就没人碰了。
     */
    @PostMapping("/retrieval-log")
    public Result<Void> retrievalLog(@Valid @RequestBody RetrievalLogReq req) {
        retrievalLogService.save(req);
        return Result.ok();
    }
}
