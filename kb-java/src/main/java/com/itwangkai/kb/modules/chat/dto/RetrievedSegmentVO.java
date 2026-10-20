package com.itwangkai.kb.modules.chat.dto;

/**
 * 一个召回片段（文档 §3.6.6 的 {@code data.segments[]}）。
 *
 * <p><b>为什么不直接把 {@code ai.dto.AiSegment} 当出参</b>：那是 {@code ai/} 包里的
 * 跨语言 DTO，它的字段跟着 §4.2 走；而对外接口的字段跟着 §3.6.6 走。两者现在恰好一样，
 * 但"恰好一样"不等于同一条契约 —— 哪天 Python 给 {@code AiSegment} 加一个内部字段，
 * 它会顺着 {@code /api/ai/retrieve} 直接漏给前端。多一个 record 换来的是
 * **内部契约与对外契约可以各自演化**。
 *
 * <p>{@code vectorScore} / {@code bm25Score} 可能为 {@code null}：
 * 调用方没传对应的 {@code withXxxScore}（Java 侧做的响应投影，见 {@code RetrieveDebugReq}）。
 *
 * @param segmentId   切片 ID，<b>由 Python 生成</b>（{@code {docId}-{indexVersion}-{chunkIndex}}）。
 *                    待定项 ② 2026-10-19 定案就是这个形态：Java 侧不再有自己的切片 ID
 *                    （{@code kb_doc_segment} 已删），所以这里不存在"两套 ID 对不上"的问题
 * @param docId       来源文档 ID
 * @param docTitle    来源文档标题
 * @param headingPath 标题层级路径
 * @param pageNo      原文页码，非分页文档为 {@code null}
 * @param content     切片正文。§3.6.6 与 §3.5.11 不同：这里是<b>检索调试</b>，
 *                    正文由 Python 直接带回来，不需要再调一次 {@code /ai/segment}。
 *                    仍然可能为空（Python 可以有选择地不回正文）
 * @param score       融合后的最终得分（启用精排则是精排分）
 * @param vectorScore 向量召回分，未请求时为 {@code null}
 * @param bm25Score   BM25 分，未请求时为 {@code null}
 * @param rerankScore 精排分；未启用精排时为 {@code null}
 */
public record RetrievedSegmentVO(String segmentId,
                                 String docId,
                                 String docTitle,
                                 String headingPath,
                                 Integer pageNo,
                                 String content,
                                 Double score,
                                 Double vectorScore,
                                 Double bm25Score,
                                 Double rerankScore) {
}
