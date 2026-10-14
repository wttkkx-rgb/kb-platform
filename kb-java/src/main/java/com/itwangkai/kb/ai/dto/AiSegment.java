package com.itwangkai.kb.ai.dto;

import lombok.Data;

/**
 * 一个召回片段。{@code /ai/retrieve} 的响应元素与 SSE 的 {@code retrieval} 事件共用这个结构
 * （文档 §3.6.5 那句话：「检索调试页也用这个结构」）。
 */
@Data
public class AiSegment {

    /**
     * 切片 ID。
     *
     * <p><b>注意它不一定是 {@code kb_doc_segment.id}</b>：这个字段大概率是向量库侧的 ID
     * （Python 生成），而 {@code kb_doc_segment.id} 是 Java 生成的雪花号。两边如果不是同一个值，
     * {@code ai_retrieval_log.segment_ids} 就回查不到切片表，bad case 回溯直接失效。
     * 这正是待定项 ②，等 Python 侧起来时当面定。
     */
    private String segmentId;

    private String docId;

    private String docTitle;

    /** 形如 {@code 第三章 考勤 > 3.2 年假}，用来在原文里定位。 */
    private String headingPath;

    private Integer pageNo;

    /**
     * 切片正文。
     *
     * <p>列表类响应里可能为空 —— 文档 §3.5.11 的规定是「元数据在 Java、正文在向量库」，
     * 要展示原文得单独取（{@code /api/doc/segment/{segmentId}}）。别假设这里一定有内容。
     */
    private String content;

    /** 融合后的最终得分（启用了 rerank 就是精排分）。 */
    private Double score;

    /** 向量召回分。 */
    private Double vectorScore;

    /** BM25 分。 */
    private Double bm25Score;

    /** 精排分。 */
    private Double rerankScore;
}
