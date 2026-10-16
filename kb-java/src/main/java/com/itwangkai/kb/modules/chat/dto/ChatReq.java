package com.itwangkai.kb.modules.chat.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * RAG 问答请求体（文档 §3.6.5）。
 *
 * <p><b>这里没有 {@code history} 字段，不是漏了</b>：§3.6.5 的请求体表里没有它，
 * 而 §4.3 写明「历史轮次由 Java 从库里的消息记录组装后传下来」。所以多轮上下文
 * 一律以库里的消息为准，调用方说了不算 —— 否则前端可以伪造一整段不存在的对话历史，
 * 而模型会当真（那是把"上下文"这个权限边界的另一面交出去了）。
 *
 * <p><b>{@code retrievalMode} 与检索调试（§3.6.6）的白名单不一样</b>：
 * 这里按 §3.6.5 收 {@code auto} / {@code vector} / {@code hybrid}，默认 {@code auto}。
 * {@code auto} 的语义是"让服务端挑"，所以 Java <b>不下发这个字段</b>，由 kb-ai 用它的默认
 * （{@code hybrid}）—— 谁有能力谁挑：Java 并不知道对面有没有配向量检索。
 * {@code /ai/retrieve} 明确不收 {@code auto}，因为那个接口存在的意义就是"把挑的过程摊开"。
 *
 * <p><b>{@code topK} 与 {@code enableRerank} 的默认值都跟 §3.6.5 走</b>（5 / true），
 * 与检索调试的（10 / false）不同，不是抄错。
 */
@Data
public class ChatReq {

    /** 不传则新建会话（§3.6.5）。字符串形态的雪花 ID，格式不对落 {@code 10001} */
    private String sessionId;

    /** 用户问题，1~2000 字符（与 {@code ai_retrieval_log.question} 的列宽一致） */
    @NotBlank(message = "question 不能为空")
    @Size(max = 2000, message = "question 不能超过 2000 个字符")
    private String question;

    /**
     * 限定检索的知识库。<b>服务端会与用户可见集合求交集，越权部分忽略</b>（§3.6.5 原文）。
     *
     * <p>不传时用<b>会话里存的那份</b>（§3.6.1 建会话时可以限定），会话里也没有就用全部可见库。
     */
    private List<String> kbIds;

    /** 召回条数，默认 5，范围 1~20（§3.6.5）。这是"答案要收敛"的口径 */
    @Min(value = 1, message = "topK 至少为 1")
    @Max(value = 20, message = "topK 不能超过 20")
    private Integer topK;

    /** {@code auto}（默认）/ {@code vector} / {@code hybrid} */
    private String retrievalMode;

    /** 是否启用精排，默认 {@code true}（§3.6.5）。当前 kb-ai 还没有精排实现，等于空转 */
    private Boolean enableRerank;

    /**
     * 采样温度，可选。§3.6.5 给了这个参数，但 §4.3 的字段表漏了它 ——
     * 不往下传的后果是界面上调了温度、实际不生效，且不报任何错（待定项 ⑭ 的第二条）。
     */
    private Double temperature;
}
