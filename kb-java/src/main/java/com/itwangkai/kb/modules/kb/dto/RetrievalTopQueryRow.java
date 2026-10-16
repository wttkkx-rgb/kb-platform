package com.itwangkai.kb.modules.kb.dto;

import lombok.Data;

/**
 * {@code ai_retrieval_log} 按问题聚合的一行（{@code KbStatsMapper.xml} 的 resultType）。
 *
 * <p>{@code question} 是 {@code VARCHAR(2000)}，这里按<b>原文</b>分组。
 * 表上有 {@code idx_question(question(64))} 前缀索引，但它对 {@code GROUP BY question}
 * 帮不上忙（前缀索引不能用来判等）—— 这是已知的、可接受的代价：
 * 这个查询跑在"最近 N 天"的窗口里，行数受时间裁剪；真要优化，
 * 正确做法是加一个归一化后的短列（{@code question_key}）并先解决待定项 ⑤
 * （"归一化在哪一侧做、规则是什么"）。
 *
 * <p><b>未归一化是当前的真实状态，别在测试里假装它归一化了</b>：
 * {@code "年假有几天"} 与 {@code "年假有几天？"} 会算成两组（见待定项 ⑤）。
 * 真机脚本里刻意放了这样一对，用来把这个现状钉成"已知行为"而不是"偶发 bug"。
 */
@Data
public class RetrievalTopQueryRow {

    /** 问题原文 */
    private String question;

    /** 被问次数 */
    private Long askCount;

    /** 其中 {@code hit = 1} 的次数；{@code > 0} 即"命中过" */
    private Long hitCount;
}
