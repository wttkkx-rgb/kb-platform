package com.itwangkai.kb.modules.chat.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 检索调试请求体（文档 §3.6.6）。
 *
 * <p><b>{@code topK} 的默认值与上限和问答（§3.6.5）不一样，不是抄错</b>：
 * 问答是 5 / 1~20（答案要收敛），调试是 10 / 1~50（就是要多看几条、看粗排和精排的差别）。
 *
 * <p><b>{@code retrievalMode} 没有加 {@code @Pattern}</b>，与 {@code DocQuery} 同一个理由：
 * 它的合法值还有第二个"实现方"，写在注解里就会分叉。这里交给 Service 用白名单判，
 * 不合法落 {@code 10001}。
 *
 * <p><b>{@code withVectorScore} / {@code withBm25Score} 是 Java 侧的响应投影开关，
 * 不会发给 Python</b>。§4.2 的 {@code /ai/retrieve} 请求体里没有这两个字段，
 * 而它的响应本来就带 {@code vectorScore} / {@code bm25Score} —— 所以"要不要看分项分"
 * 完全可以在 Java 侧决定：始终向 Python 要全量，再把调用方没要的字段置空。
 * 这样做的代价是白传了几十字节，换来的是 <b>§4.2 的跨服务契约一个字段都不用改</b>。
 * 反过来把它们加进 {@code AiRetrieveReq}，就变成"Java 想让 Python 少算点"，
 * 而 Python 那边做的是同一件事，加字段只是多一种口径。
 */
@Data
public class RetrieveDebugReq {

    /** 查询语句。§3.6.6 只写"是"，没写长度；按 {@code ai_retrieval_log.question} 的
     *  {@code VARCHAR(2000)} 收口 —— 这条问题最终会经 {@code #37} 落进那张表 */
    @NotBlank(message = "question 不能为空")
    @Size(max = 2000, message = "question 不能超过 2000 个字符")
    private String question;

    /** 限定知识库，可选。与用户可见集合求交集，越权部分忽略（§3.6.6） */
    private List<String> kbIds;

    /** 召回条数，默认 10，范围 1~50 */
    @Min(value = 1, message = "topK 至少为 1")
    @Max(value = 50, message = "topK 不能超过 50")
    private Integer topK;

    /** {@code vector} / {@code hybrid}，默认 {@code hybrid} */
    private String retrievalMode;

    /** 是否启用精排，默认 {@code false}（调试时便于对比粗排 / 精排） */
    private Boolean enableRerank;

    /** 是否返回向量召回分 */
    private Boolean withVectorScore;

    /** 是否返回 BM25 分 */
    private Boolean withBm25Score;
}
