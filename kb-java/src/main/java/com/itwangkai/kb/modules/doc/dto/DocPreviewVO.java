package com.itwangkai.kb.modules.doc.dto;

/**
 * 文档在线预览（2026-10-25 新增，§3.5.12）。
 *
 * <p>预览不是"再写一个下载接口"，而是把**能直接读的内容**转成前端能渲染的形态：
 * <ul>
 *   <li>{@code mode = text}：{@code .txt} / {@code .md} / {@code .docx} 的正文已抽成纯文本，
 *       放在 {@code content} 里；</li>
 *   <li>{@code mode = pdf}：PDF 交给浏览器自带的阅读器渲染，这里只有元数据，
 *       前端拿 {@code /api/doc/{id}/download} 的字节造 Blob URL 塞进 {@code <iframe>}；</li>
 *   <li>{@code mode = unsupported}：后端没有这个格式的抽取器，前端提示"下载查看"。</li>
 * </ul>
 *
 * <p><b>为什么 docx 在 Java 侧拆、不转调 kb-ai</b>：预览要的是"原文长得像不像"，
 * 不是"切片对不对"。用 JDK 自带的 {@code java.util.zip} 读 {@code word/document.xml}
 * 再剥标签就够了，不引入 POI（一个 10MB+ 的依赖只为一次预览不划算），
 * 也不会把"当前库有没有权限"这件事多绕一层到 Python。
 *
 * <p><b>{@code truncated}</b> 是真实可能发生的：预览只取前
 * {@code PREVIEW_MAX_CHARS} 个字符（防止一份几 MB 的日志把浏览器卡死）。
 * 前端必须把"内容不完整、请下载看全文"显示出来 —— 静默截断比不预览更糟。
 *
 * @param docId     文档 ID
 * @param fileName  原始文件名（含后缀）
 * @param fileType  归一化类型：{@code pdf / docx / md / txt}
 * @param mode      {@code text} / {@code pdf} / {@code unsupported}
 * @param content   {@code mode=text} 时的正文；其它模式为 {@code null}
 * @param truncated 正文是否被截断
 * @param size      原始文件字节数（给前端显示"这个文件多大"）
 */
public record DocPreviewVO(
        Long docId,
        String fileName,
        String fileType,
        String mode,
        String content,
        boolean truncated,
        long size) {
}