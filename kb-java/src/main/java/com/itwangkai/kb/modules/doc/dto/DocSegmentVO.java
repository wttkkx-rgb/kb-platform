package com.itwangkai.kb.modules.doc.dto;

/**
 * {@code GET /api/doc/{id}/segments/{segmentId}} 的响应（文档 §3.5.11）。
 *
 * <p><b>引用溯源 UI 的支撑数据</b>：答案里的 {@code [1][2]} 编号点开后，右侧栏要展示
 * 这一段原文与它的出处（哪份文档、第几页、在哪个标题下）。
 *
 * <p><b>正文与定位信息都不在 Java 手里</b>：这个 record 的每个字段都是从 kb-ai 的
 * {@code /ai/segment} 原样搬回来的。{@code kb_doc_segment} 那张表已经在 V7 删掉 ——
 * 它从建成起就没有写入方，双写只会带来不一致。所以这里的 {@code docId} 是
 * <b>kb-ai 回的</b>，不是入参里的 {@code id}（服务层会核一次两者是否一致，
 * 不一致说明 segmentId 与 docId 不是一对）。
 *
 * @param segmentId   切片 ID，形态 {@code {docId}-{indexVersion}-{chunkIndex}}
 * @param docId       来源文档 ID
 * @param docTitle    来源文档标题（引用卡片上的"出自《XXX》"）
 * @param content     切片正文。<b>可能为空串</b>（历史切片），前端要能显示"原文缺失"
 * @param headingPath 标题层级路径，如 {@code 员工手册 > 第三章 考勤 > 3.2 年假}；
 *                    文档没有标题结构时为 {@code null}
 * @param pageNo      原文页码；非分页文档（md / txt / docx）为 {@code null}
 * @param score       相似度分数。<b>这里恒为 {@code null}</b> —— 分数是"某一次检索给这一段
 *                    的打分"，单独取原文没有检索上下文。§3.5.11 写的是"若由检索结果带入
 *                    则返回"，本实现没有把分数传进这条链路（前端的引用卡片本来就能从
 *                    SSE 的 {@code citations} 里拿到分数），填一个猜出来的 0 只会误导
 */
public record DocSegmentVO(String segmentId,
                           String docId,
                           String docTitle,
                           String content,
                           String headingPath,
                           Integer pageNo,
                           Double score) {
}
