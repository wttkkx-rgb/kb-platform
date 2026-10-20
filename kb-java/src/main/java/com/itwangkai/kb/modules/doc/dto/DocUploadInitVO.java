package com.itwangkai.kb.modules.doc.dto;

import java.util.List;

/**
 * 分片上传初始化的响应（文档 §3.5.2）。
 *
 * <p><b>{@code uploadedParts} 是本接口最有用的一部分</b>：它让"断点续传"从一句形容词
 * 变成一个可执行的动作 —— 客户端拿到它，只补缺的那几片。而它<b>不能是
 * "客户端自己记的进度"</b>：用户可能换了台电脑、刷新了页面、甚至换了个客户端，
 * 唯一可靠的来源是服务端真的收到了哪几片（{@code parts/} 目录下真实存在的文件）。
 *
 * <p><b>{@code fastUpload} 当前恒为 {@code false}，且 {@code docId} 恒为 {@code null}。</b>
 * 契约里它们代表"MD5 命中 → 复用已有文档、不必再传分片"。没做的理由与直传那边完全一样
 * （见 {@code DocUploadVO} 的类注释）：跨库秒传是权限事故，而向量在 kb-ai 手里、
 * 没有"复制切片给新 doc"的动作。字段留着是因为它们属于契约 ——
 * 删掉会让前端以为后端不认这个字段。
 *
 * @param uploadId      上传会话 ID。后续 {@code PUT chunk} / {@code POST complete} 都要用它
 * @param fastUpload    是否秒传。当前恒 {@code false}
 * @param docId         仅 {@code fastUpload=true} 时存在；当前恒 {@code null}
 * @param uploadedParts 服务端**已经收到**的分片序号（升序，从 1 开始）。
 *                      第一次 init 是空数组；重复 init 同一份文件会得到一个**新会话**，
 *                      所以这个数组不会跨会话累积
 */
public record DocUploadInitVO(String uploadId,
                              boolean fastUpload,
                              String docId,
                              List<Integer> uploadedParts) {
}
