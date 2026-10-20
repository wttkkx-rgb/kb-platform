package com.itwangkai.kb.modules.doc.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.itwangkai.kb.common.enums.DocStatus;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 文档元数据表 {@code kb_doc}（V1 第 5 张表，对应接口 {@code /api/doc*}）。
 *
 * <p>文件实体在对象存储（{@code oss_key} 只是 bucket 内的对象键，对外一律发预签名 URL，
 * 见 §3.5.10），本表只存元数据。切片正文也不在这里 —— 在向量库（§5.5 三条红线）。
 *
 * <p><b>这个实体的调用方</b>：{@code #36} 的 ingest 回调、{@code /api/doc} 的上传 / 删除 /
 * 重建索引 / 下载，以及 {@code modules/kb} 的删库级联。所以下面这些列<b>已经不只是
 * "如实映射"</b>：{@code fileMd5}、{@code ossKey}、{@code deptId}、{@code tags}、
 * {@code extraMeta} 都有写入方；{@code pageCount} / {@code ocr} /
 * {@code headingPathCount} 仍然<b>没有写入方</b>（{@code #36} 只带 {@code chunkCount}，
 * 见待定项 ⑨），读出来恒为默认值 —— 前端拿到 {@code 0} 不代表"解析出 0 个标题"。
 */
@Data
@TableName("kb_doc")
public class KbDoc {

    /**
     * 状态列的默认值，与建表脚本的 {@code DEFAULT 'PENDING'} 一致。
     *
     * <p>放在这里是为了让"新建文档时不必显式赋值"这件事有个明确的出处 ——
     * Step 3 的上传流程会用它。
     */
    public static final String STATUS_PENDING = "PENDING";

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long kbId;

    /**
     * 文档归属部门 → {@code sys_dept.id}（V6 新增）。
     *
     * <p><b>它存在的唯一理由是"重建索引"</b>：{@code /ai/ingest} 的 {@code deptId} 必填，
     * 上传时取"当前登录人的部门"，而重建索引必须沿用文档<b>原来的</b>归属 ——
     * 拿操作者的部门顶替，一份研发部的文档被市场部的人重建一次就换进了市场部的可见范围。
     * 详见 V6 迁移文件的头部注释。
     *
     * <p>{@code null} = V6 之前上传的历史文档，<b>不能重建索引</b>
     * （{@code DocServiceImpl#reindex} 会在动任何数据之前拒绝，并提示重新上传）。
     * 不允许在这里写一个"兜底部门"：那是往放宽可见范围的方向猜。
     */
    private Long deptId;

    /** 展示标题，默认取文件名 */
    private String title;

    /** 原始文件名（含后缀） */
    private String fileName;

    /** {@code pdf / docx / md / txt}，白名单见 §3.5.1 */
    private String fileType;

    private Long fileSize;

    /** 整文件 MD5，秒传判重依据（无唯一索引，"不重复"靠服务层） */
    private String fileMd5;

    private String ossKey;

    /** {@link DocStatus} 的名字。流转只能走 {@code DocStatusMachine} */
    private String status;

    private Integer chunkCount;

    /**
     * 索引版本号。上传时为 1，重建索引时 +1。
     *
     * <p>它同时是 {@code #36} 回调的<b>幂等判据</b>：回调带的是"我在处理第几版"，
     * 与当前值不一致就丢弃（见 {@code DocIngestServiceImpl}）。旧片段与新片段靠它隔离，
     * 所以这一列不能"顺手改成回调带什么就写什么"。
     */
    private Integer indexVersion;

    private String errorMessage;

    private Integer pageCount;

    /** 1 = 走 OCR / 0 = 否 */
    private Integer ocr;

    private Integer headingPathCount;

    private String tags;

    /** JSON 列，存原始 JSON 字符串 */
    private String extraMeta;

    private Long uploadedBy;

    private LocalDateTime createdAt;

    /**
     * 最后更新时间。<b>不由应用写入</b>，交给数据库的 {@code ON UPDATE CURRENT_TIMESTAMP(3)}。
     *
     * <p>{@code updateStrategy = NEVER} 不能去掉，理由与 {@code SysUser#updatedAt} 相同：
     * {@code updateById(entity)} 会把实体里所有非 null 字段写进 SET，而实体是从库里查出来的，
     * 这个字段一定非 null，于是被显式写回旧值、数据库的 ON UPDATE 永远不触发。
     *
     * <p>本表的更新路径目前<b>全是手写 SQL</b>（{@code KbDocMapper#applyStatus}），
     * 那条语句刻意不把 {@code updated_at} 列进 SET —— 所以它<b>真的会动</b>，
     * 而且这一点在真库上用 {@code tools/verify/internal_gate.py} 验过（H2 证不了）。
     * 留着这个注解防的是以后有人图省事改成 {@code updateById}。
     */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime updatedAt;

    private Integer deleted;
}
