package com.itwangkai.kb.modules.doc.dto;

/**
 * 文档详情（文档 §3.5.6）= {@link DocVO} 的字段 + 下面这几个。
 *
 * <p><b>为什么是"再来一份平铺的 record"而不是 {@code extends DocVO}</b>：
 * record 不能被继承（它是 final 的）。也没有改成"详情 = {@code DocVO} + 一个 extras 子对象"——
 * 那会让前端读同一个概念要分两处取值（{@code data.title} vs {@code data.extra.tags}），
 * 而 §3.5.6 的措辞是"在列表字段基础上<b>增加</b>"，即同一层。
 *
 * <p><b>{@code extraMeta} 原样下发 JSON 字符串，不反序列化成对象。</b>
 * 它的来源是 §3.5.1 表单里的自定义元数据，Java 侧不知道它的 schema ——
 * 反序列化再序列化一轮，只会让"写进去的是什么"和"读出来的是什么"失去一一对应
 * （键顺序、数字精度、{@code 1.0} 变 {@code 1}），而调用方本来就要自己 parse。
 * 与 {@code ai_retrieval_log.segment_ids} 存 JSON 文本是同一个取舍。
 *
 * @param indexVersion     索引版本号。重建索引时递增，也是 {@code #36} 回调的幂等判据
 * @param pageCount        原文档页数；<b>允许为 null</b>（非分页文档，或还没解析）
 * @param ocr              是否走了 OCR
 * @param headingPathCount 标题层级路径数（判断切片结构质量用）
 * @param tags             逗号分隔标签；无标签时为 {@code null}
 * @param extraMeta        业务自定义元数据的 JSON 文本；无则为 {@code null}
 */
public record DocDetailVO(String id,
                          String kbId,
                          String kbName,
                          String title,
                          String fileName,
                          String fileType,
                          Long fileSize,
                          String status,
                          Integer chunkCount,
                          String errorMessage,
                          String uploadedByName,
                          String createdAt,
                          String updatedAt,
                          Integer indexVersion,
                          Integer pageCount,
                          boolean ocr,
                          Integer headingPathCount,
                          String tags,
                          String extraMeta) {
}
