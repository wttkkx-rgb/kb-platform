package com.itwangkai.kb.modules.doc.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 文档列表查询的<b>数据库行</b>（{@code KbDocMapper.xml} 的 {@code selectList} resultType）。
 *
 * <p>为什么不直接映射到 {@link DocVO}：{@code DocVO} 是 record，而 {@code id} / {@code kbId}
 * 在 VO 里是 {@code String}（19 位雪花 ID 超出 JS 安全整数范围），库里是 {@code BIGINT}。
 * 与 {@code KbListRow} 同一个理由：行 = 库里的形状，转换统一在 {@code DocConverter}。
 *
 * <p>{@code kbName} 来自 {@code LEFT JOIN kb_info}，理论上可能是 null（库被删了但文档行还在）。
 * 用 LEFT JOIN 而不是 INNER JOIN 是刻意的：INNER JOIN 会让这种文档从列表里凭空消失，
 * 而"文档没了"和"所属库没了"是两件不同的事 —— 前者该显示成异常，后者至少还能让人看见、
 * 知道要清理。既有的 {@code KbInfoMapper.xml} 用 LEFT JOIN 补 {@code ownerName} 也是同一个道理。
 *
 * <p><b>{@code uploadedByName} 不在这里</b>：它要查 {@code sys_user}，而跨模块不允许
 * JOIN 别人的表（§5.3 R2），只能走 {@code UserService#idToName} 的批量接口。
 * 所以本行只带 {@code uploadedBy}（ID），名字由 Service 补齐后传给转换器。
 */
@Data
public class DocListRow {

    private Long id;
    private Long kbId;
    /** 所属知识库名，join 不到时为 null */
    private String kbName;

    private String title;
    private String fileName;
    /** {@code pdf / docx / md / txt} */
    private String fileType;
    private Long fileSize;

    private String status;
    private Integer chunkCount;
    private String errorMessage;

    /** 上传人 ID。名字由 {@code UserService#idToName} 批量补 */
    private Long uploadedBy;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
