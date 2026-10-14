package com.itwangkai.kb.modules.kb.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库表 {@code kb_info}。字段与建表脚本 V1__init_schema.sql 一一对应。
 *
 * <p>三条与表结构绑定的约定（和 {@code SysUser} 一样，不重复解释：
 * {@code id} 用雪花、时间戳交给数据库默认值、{@code deleted} 由全局逻辑删除接管，
 * 所以都不需要额外注解）。
 *
 * <p><b>{@code chunkSize} / {@code chunkOverlap} / {@code embeddingModel} 只是"参数"，
 * 不是"生效中的配置"。</b> 它们会被传给 Python 侧做切片，改完之后已有文档不会自动重切
 * —— 必须对文档调 {@code POST /api/doc/{id}/reindex}。这正是 §3.3.4 要返回
 * {@code needReindex} 提示的原因：不提示的话，用户改完参数、以为检索质量变了，
 * 实际用的还是老索引，这种问题查起来非常费劲。
 */
@Data
@TableName("kb_info")
public class KbInfo {

    /** 仅创建人/授权可见（默认） */
    public static final String VISIBILITY_PRIVATE = "PRIVATE";

    /** 全公司可读 */
    public static final String VISIBILITY_INTERNAL = "INTERNAL";

    /** 切片长度取值范围（文档 §3.3.1） */
    public static final int CHUNK_SIZE_MIN = 200;
    public static final int CHUNK_SIZE_MAX = 2000;

    /** 文档已就绪状态（{@code kb_doc.status}，见 §1.7 状态机）。统计里的 readyCount 用它 */
    public static final String DOC_STATUS_READY = "READY";

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String name;

    /** 英文标识 {@code ^[a-z0-9_-]{2,32}$}。不传时由服务端生成，见 KbCodes */
    private String code;

    private String description;

    /** {@link #VISIBILITY_PRIVATE} / {@link #VISIBILITY_INTERNAL} */
    private String visibility;

    private Integer chunkSize;

    private Integer chunkOverlap;

    /** 向量模型标识；{@code null} = 沿用服务端配置 */
    private String embeddingModel;

    /** 创建人 → {@code sys_user.id}。列表接口的 ownerName 靠它 join */
    private Long ownerId;

    private LocalDateTime createdAt;

    /**
     * 最后更新时间。<b>这个字段永远不由应用写入</b>，交给数据库的
     * {@code ON UPDATE CURRENT_TIMESTAMP(3)}（见 V1 建表语句）。
     *
     * <p>{@code updateStrategy = NEVER} 不能去掉，原因是 MySQL 的语义：
     * <b>ON UPDATE 只在"该列没有出现在 SET 子句里"时才自动填值</b>。
     * 而 {@code updateById(entity)} 会把实体里所有非 null 字段都写进 SET
     * —— 实体是从库里查出来的，{@code updatedAt} 一定非 null，于是它会被
     * 显式写回**旧值**，ON UPDATE 完全不生效，表现为"改了数据但 updated_at 不动"。
     * 列表是按 updated_at 倒序排的，这个 bug 会让刚改过的库沉在列表底部。
     *
     * <p>（同一个坑 {@code SysUser} / {@code SysDept} / {@code KbGrant} 也都补上了这个注解 ——
     * {@code SysUser} 那边是**真的会踩**：编辑用户 / 禁用 / 重置密码 / 自助改密四条路径
     * 都是「先查出来、改几个字段、再 updateById」；另外两个暂时踩不到，属于潜伏位。
     * 三个实体的注释互相引用，改一处记得看一眼另外两处。）
     */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime updatedAt;

    private Integer deleted;
}
