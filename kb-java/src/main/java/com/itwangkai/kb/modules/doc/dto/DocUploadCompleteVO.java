package com.itwangkai.kb.modules.doc.dto;

/**
 * 合并分片的响应（文档 §3.5.4）。
 *
 * <p><b>为什么不像 §3.5.1 那样回一整份 {@code DocUploadVO}</b>：契约里只有两个字段，
 * 而"文件多大、MD5 是什么"这些值前端在 init 时就已经知道了（它自己算的）。
 * 多回一遍不但没用，还会让人以为"这里也支持秒传、也有 fastUpload"——
 * 分片上传这条路<b>结构上就没有这个分支</b>。
 *
 * <p>拿到 {@code docId} 之后前端要做的事与直传完全一样：改用
 * {@code GET /api/doc/{id}/status} 轮询。{@code status} 是 {@code PENDING}
 * 只代表"投递成功了"，不代表"解析完了"。
 *
 * @param docId  文档 ID，前端用它轮询状态
 * @param status 固定 {@code PENDING}；投递失败会抛 {@code 50002}、不会有这个响应
 */
public record DocUploadCompleteVO(String docId, String status) {
}
