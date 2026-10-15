package com.itwangkai.kb.modules.chat.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 新建会话请求体（文档 §3.6.1）。
 *
 * <p>ID 一律 {@code String}（§1.6）：19 位雪花 ID 超出 JS 安全整数范围，
 * 前端传回来的都是字符串，这里统一走 {@code IdUtils.parseLong}，格式不对落 {@code 10001}。
 */
@Data
public class SessionCreateReq {

    /**
     * 限定检索范围的知识库 ID 数组，可选。
     *
     * <p><b>这里不做权限校验，原样落库</b>，理由有两条：
     * <ol>
     *   <li>§3.6.5 把"与用户可见集合求交集"明确定在<b>提问那一刻</b>
     *       （原文：「服务端会与用户可见集合求交集，越权部分忽略」）。
     *       建会话时也求一次交集，等于把同一个规则放在两处，两处迟早不一致。</li>
     *   <li>交集运算的结果没法映射回 {@code kb_ids} 的三态。它的语义是
     *       {@code NULL} = 不限、非空列表 = 限定这些库；"求交集后为空"既不是"不限"、
     *       也不是任何一组具体库。若在此时落成 {@code NULL}，反而把范围<b>放大</b>成
     *       "所有可见库"——这是把一个更严的意图执行成了更宽的结果。</li>
     * </ol>
     * 所以存进来的是"用户的意图"，真正生效的过滤在 {@code ChatProxyService} 里做。
     */
    private List<String> kbIds;

    /** 标题，可选，默认「新会话」；首轮问答后由服务端改写为问题摘要（§3.6.1） */
    @Size(max = 128, message = "title 不能超过 128 个字符")
    private String title;
}
