package com.itwangkai.kb.modules.doc.dto;

import lombok.Data;

/**
 * 状态接口与两个写操作的<b>轻量数据库行</b>（文档 §3.5.7）。
 *
 * <p>为什么不复用 {@code KbDoc} 实体或 {@code DocDetailRow}：§3.5.7 是
 * <b>前端每 2 秒轮询一次</b>的接口，而且文档明确写着"只返回轻量字段"。
 * 详情行里带着 {@code extra_meta}（JSON，业务自定义、可能很大）和 {@code tags}，
 * 2 秒一次地把它们从库里搬出来再丢掉，纯属浪费 —— 这是唯一一个"轮询量级"的接口，
 * 值得为它单开一个窄视图。
 *
 * <p>反过来，删除（§3.5.8）与重建索引（§3.5.9）也用这一份：它们需要的正是
 * "这条文档属于哪个库（判权限）、现在什么状态（判能不能动）、版本几（算新版本）"，
 * 一个字不多、一个字不少。让四个读路径共用同一个窄视图，比让其中三个各自
 * 拼一份自己的列清单更不容易漏。
 */
@Data
public class DocStatusRow {

    private Long id;
    private Long kbId;
    private String status;
    private Integer chunkCount;
    private String errorMessage;

    /** 重建索引要拿它算新版本，也是 {@code #36} 回调的幂等判据 */
    private Integer indexVersion;
}
