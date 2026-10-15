package com.itwangkai.kb.modules.doc.dto;

/**
 * 文档列表项（文档 §3.5.5 的 {@code data.list[]}）。
 *
 * <p><b>ID 全部用 String</b>，理由同 {@code KbVO}：19 位雪花 ID 超过 JS 的
 * {@code Number.MAX_SAFE_INTEGER}，给数字会被前端悄悄改掉末尾几位。
 *
 * <p><b>不带 {@code indexVersion} / {@code pageCount} / {@code tags} 这些</b>：
 * §3.5.5 的字段表里没有它们，而且列表是给人扫的，一页 10 行不需要这些。
 * 它们都在详情（§3.5.6）里。<b>也不带 {@code ossKey}</b> —— 见 {@code DocDetailRow} 的说明。
 *
 * @param id              文档 ID
 * @param kbId            所属知识库 ID
 * @param kbName          所属知识库名；库被删但文档行还在时为 {@code null}
 * @param title           展示标题
 * @param fileName        原始文件名（含后缀）
 * @param fileType        {@code pdf / docx / md / txt}
 * @param fileSize        字节数
 * @param status          {@code PENDING / PARSING / EMBEDDING / READY / FAILED}
 * @param chunkCount      切片数
 * @param errorMessage    {@code FAILED} 时的原因，其它状态为 {@code null}
 * @param uploadedByName  上传人昵称；<b>允许为 null</b>（上传人已被停用/删除）
 * @param createdAt       上传时间，ISO-8601 带时区
 * @param updatedAt       最后更新时间，ISO-8601 带时区
 */
public record DocVO(String id,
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
                    String updatedAt) {
}
