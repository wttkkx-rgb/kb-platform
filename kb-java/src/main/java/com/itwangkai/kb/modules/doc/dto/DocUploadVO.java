package com.itwangkai.kb.modules.doc.dto;

/**
 * 上传的响应（文档 §3.5.1）。
 *
 * <p><b>{@code docId} 是前端唯一需要的东西</b> —— 拿到它就能轮询
 * {@code GET /api/doc/{id}/status}。其余字段是"让用户当场确认自己传对了没有"：
 * 文件名、大小、MD5 都不是给程序看的，是给人看的（传错文件时立刻能发现，
 * 而不是等解析完发现内容不对）。
 *
 * <p><b>{@code fastUpload} 现在恒为 {@code false}，这是刻意的。</b>
 * 契约里它的含义是"MD5 已存在 → 复用已有向量，不重复上传"。本轮没做，原因不是"来不及"：
 * <ol>
 *   <li><b>跨库秒传是权限事故。</b>A 库传的文件与 B 库某文件 MD5 相同时，
 *       "复用向量"意味着 A 库的读者拿到了 B 库的内容 —— 而 MD5 相同不代表
 *       "这两份文档的可见范围相同"。要做得安全，必须<b>限定在同一个库内</b>判重，
 *       并且复制切片元数据（向量库那边要真的多一份，或者有一个引用计数）。</li>
 *   <li><b>向量不在 Java 手里。</b>切片存在 kb-ai 的库里（{@code chunk} 表按 {@code doc_id} 存），
 *       "复用"意味着让 kb-ai 把旧 doc 的切片复制给新 doc，而 {@code /ai/ingest} 的契约里
 *       没有这个动作。</li>
 * </ol>
 * 所以先老实返回 {@code false}。字段留着是因为它是契约的一部分 ——
 * 直接删掉会让前端对接时以为"这个后端不认这个字段"，而真相是"这一版还没有这个能力"。
 * （待定项 ① 2026-10-19 定案为"Java 不写切片元数据"，所以上面第 1 条里"复制切片元数据"
 * 这个前提本身也没了：真要实现秒传，得让 kb-ai 那边整份复制切片，Java 侧没有落点。）
 *
 * @param docId        文档 ID，前端用它轮询状态
 * @param status       固定 {@code PENDING}（投递成功时）。投递失败会抛 {@code 50002}、
 *                     <b>不会</b>返回这个响应 —— 见 {@code DocServiceImpl#upload} 的说明
 * @param fastUpload   是否秒传。当前恒 {@code false}，理由见类注释
 * @param fileName     原始文件名（含后缀，服务端做过净化）
 * @param fileSize     字节数
 * @param fileMd5      整文件 MD5（小写十六进制）。落库到 {@code kb_doc.file_md5}，
 *                     将来做秒传 / 去重的基础，也是"两个文件是不是同一份"的唯一可靠判据
 * @param fileType     归一化之后的类型：{@code pdf / docx / md / txt}。
 *                     <b>与用户传的后缀不一定相同</b>（{@code .markdown} 会归一成 {@code md}），
 *                     回传它是为了让前端能显示"服务端认为这是什么"
 * @param indexVersion 索引版本号，上传时固定 1。与 §3.5.9 重建索引的响应同口径，
 *                     便于把前端看到的版本与 {@code #36} 回调日志里的版本对上
 */
public record DocUploadVO(String docId,
                          String status,
                          boolean fastUpload,
                          String fileName,
                          long fileSize,
                          String fileMd5,
                          String fileType,
                          Integer indexVersion) {
}
