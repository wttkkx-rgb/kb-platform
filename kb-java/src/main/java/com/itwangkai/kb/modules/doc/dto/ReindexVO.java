package com.itwangkai.kb.modules.doc.dto;

/**
 * 重建索引 / 重试的响应（文档 §3.5.9）。
 *
 * <p>回 {@code indexVersion} 是<b>必须的，不是顺手带的</b>：重建的全部意义就是
 * "让新旧片段不混淆"，而调用方（以及排查问题的人）需要一个能把它和
 * {@code #36} 回调日志对上的版本号。只回一个 {@code status: PENDING} 的话，
 * 现场只能看到"它又在解析了"，看不出这一轮是哪一版。
 *
 * <p>{@code status} 固定是 {@code PENDING}（重建就是把状态机推回起点）。
 * 之所以还是把它放进响应，是为了让这个返回值与 §3.5.1 上传的响应形状一致 ——
 * 前端可以复用同一段"拿到 docId + status 后开始轮询"的代码。
 *
 * @param docId        文档 ID
 * @param status       固定 {@code PENDING}
 * @param indexVersion 递增之后的索引版本号
 */
public record ReindexVO(String docId, String status, Integer indexVersion) {
}
