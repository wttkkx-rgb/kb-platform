package com.itwangkai.kb.modules.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 部门表 {@code sys_dept}。
 *
 * <p>树形结构用 {@code parentId} 自关联。没上闭包表/路径枚举，因为部门数量在公司内部
 * 通常只有几十到上百个，全量加载到内存里递归建树完全够用，接口文档 §3.2.1 也明确
 * "测试环境数据量小，直接全量返回，不分页"。
 *
 * <p>{@code parentId} 的根节点是 {@code 0} 而不是 {@code null}：表里是
 * {@code BIGINT NOT NULL DEFAULT 0}，这样不用处理 null 判断，索引也能正常用。
 */
@Data
@TableName("sys_dept")
public class SysDept {

    /** 根部门的 parentId 约定值 */
    public static final long ROOT_PARENT_ID = 0L;

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private Long parentId;

    private String name;

    /** 同级排序，升序。列名是 MySQL 非保留字，但 DDL 里仍加了反引号以防万一 */
    private Integer sort;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    private Integer deleted;
}
