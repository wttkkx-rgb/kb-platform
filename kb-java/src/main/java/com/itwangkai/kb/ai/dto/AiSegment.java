package com.itwangkai.kb.ai.dto;

import lombok.Data;

/**
 * 一个召回片段。{@code /ai/retrieve} 的响应元素与 SSE 的 {@code retrieval} 事件共用这个结构
 * （文档 §3.6.5 那句话：「检索调试页也用这个结构」）。
 */
@Data
public class AiSegment {

    /**
     * 切片 ID。<b>由 Python 生成</b>，形态 {@code {docId}-{indexVersion}-{chunkIndex}}
     * （{@code kb-ai} 的 {@code segment_id_for}，确定性 —— 同一份文档重跑得到同一批 ID）。
     *
     * <p><b>待定项 ② 已按这个定案（2026-10-19）</b>：Java 侧不再生成切片 ID
     * （{@code kb_doc_segment} 那张表已删，见 V7），所以这个字段与 Java 之间没有"两套 ID"的问题 ——
     * 它就是唯一的一套。{@code ai_retrieval_log.segment_ids} 存的就是它，
     * bad case 回溯时拿它去 kb-ai 查得到切片，也能从里面读出 docId 与版本。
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
     * <p>列表类响应里可能为空 —— 要展示原文得单独取
     * {@code GET /api/doc/{id}/segments/{segmentId}}（§3.5.11，由 Java 转调 kb-ai
     * 的 {@code /ai/segment}）。别假设这里一定有内容。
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
