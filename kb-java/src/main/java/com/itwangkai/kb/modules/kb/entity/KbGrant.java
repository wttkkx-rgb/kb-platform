package com.itwangkai.kb.modules.kb.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库授权表 {@code kb_grant}（文档 §3.4）。
 *
 * <p>{@code subject_type} + {@code subject_id} 是一个"多态外键"：DEPT 时指向
 * {@code sys_dept.id}，USER 时指向 {@code sys_user.id}。<b>所以它没法建真正的外键约束</b>
 * —— 这也是"授权主体不存在"要靠服务层判、并返回业务码 {@code 20004} 的原因，
 * 而不是靠数据库报外键错误。
 *
 * <p>{@code include_sub_dept} 只在 {@code subject_type = 'DEPT'} 时有意义，
 * 但列上没有约束拦着 —— USER 行写 1 也不会有任何作用（判定 SQL 里只对 DEPT 用）。
 * 默认给 1 是照文档 §3.4.1 的「默认 true」。
 */
@Data
@TableName("kb_grant")
public class KbGrant {

    public static final String SUBJECT_DEPT = "DEPT";
    public static final String SUBJECT_USER = "USER";

    public static final String PERM_READ = "READ";
    public static final String PERM_WRITE = "WRITE";
    public static final String PERM_MANAGE = "MANAGE";

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long kbId;

    /** {@link #SUBJECT_DEPT} / {@link #SUBJECT_USER} */
    private String subjectType;

    private Long subjectId;

    /** {@link #PERM_READ} / {@link #PERM_WRITE} / {@link #PERM_MANAGE} */
    private String permLevel;

    /** 部门授权是否含子部门；仅 {@code subjectType = DEPT} 有意义 */
    private Integer includeSubDept;

    /** 授权人 → {@code sys_user.id} */
    private Long grantedBy;

    private LocalDateTime grantedAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    private Integer deleted;
}
