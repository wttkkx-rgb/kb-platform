package com.itwangkai.kb.modules.kb.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 列表/详情查询的<b>数据库行</b>（{@code KbInfoMapper.xml} 的 resultType）。
 *
 * <p>为什么不直接让 SQL 映射到 {@link KbVO}：VO 是 record，而 {@code id}/{@code ownerId}
 * 在 VO 里是 {@code String}（JS 精度问题），在库里是 {@code BIGINT}。
 * 让 MyBatis 直接填 record 需要在「构造器参数自动映射」上赌配置，
 * 且类型不同还得再转换一次。这里保持"行 = 库里的形状"，转换统一在
 * {@code KbConverter} 里做，和其它模块一致。
 *
 * <p>统计三件套（{@code docCount}/{@code readyCount}/{@code chunkCount}）是 SQL 里
 * 用标量子查询算出来的，不是表上的列 —— 它们一起查回来，避免前端为了列表
 * 每行再打三次接口（N+1 查询）。
 *
 * <p>{@code ownerName} 来自 {@code LEFT JOIN sys_user}，所以<b>可能是 null</b>：
 * 创建人被停用/逻辑删除后 join 不上。用 LEFT JOIN 而不是 INNER JOIN，
 * 否则"创建人没了"的知识库会从列表里凭空消失 —— 那是数据丢失级别的误导。
 */
@Data
public class KbListRow {

    private Long id;
    private String name;
    private String code;
    private String description;
    private String visibility;
    private Integer chunkSize;
    private Integer chunkOverlap;
    private String embeddingModel;
    private Long ownerId;
    /** 创建人昵称，join 不到时为 null */
    private String ownerName;

    private Long docCount;
    private Long readyCount;
    private Long chunkCount;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
