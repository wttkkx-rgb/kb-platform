package com.itwangkai.kb.modules.chat.dto;

/**
 * 一条引用（文档 §3.6.5 的 {@code citations} 元素）。
 *
 * <p><b>为什么这里反序列化成对象，而 {@code DocDetailVO.extraMeta} 却是原样透传字符串</b>：
 * 判据是"schema 归不归我们管"。{@code extraMeta} 是用户在上传表单里自己填的，
 * Java 侧不知道它长什么样，反序列化再序列化一轮只会让"写进去的"和"读出来的"失去一一对应；
 * 而 {@code citations} 的结构由 §3.6.5 明确规定（就是下面这七个字段），
 * Java 侧是它的契约所有者 —— 这时候给出强类型，前端才有一个稳定的读法，
 * 不必自己 parse 一个"结构随 Python 心情变"的字符串。
 *
 * <p>代价是：Python 若多写了字段，这里会<b>丢掉</b>。这是刻意的取舍 ——
 * 拿一个未定义字段前端也没法用，而让它悄悄流过去，等于契约之外还有暗路。
 * 真要加字段，先改 §3.6.5。
 *
 * @param index       答案里 {@code [n]} 的编号，从 1 开始
 * @param docId       来源文档 ID（跳转用，配合 §3.5.11）
 * @param docTitle    来源文档标题
 * @param headingPath 标题层级路径，用于在原文里定位
 * @param pageNo      原文页码；<b>允许为 null</b>（非分页文档）
 * @param segmentId   切片 ID（跳转用）
 * @param snippet     命中片段摘要，供侧栏直接展示
 */
public record CitationVO(Integer index,
                         String docId,
                         String docTitle,
                         String headingPath,
                         Integer pageNo,
                         String segmentId,
                         String snippet) {
}
