package com.itwangkai.kb.modules.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户表 {@code sys_user}。字段与建表脚本 V1__init_schema.sql 一一对应。
 *
 * <p>几条与表结构约定绑定的说明：
 * <ul>
 *   <li><b>{@code id} 用 {@link IdType#ASSIGN_ID}（雪花）</b>，与 {@code application-dev.yml}
 *       里的 {@code id-type: ASSIGN_ID} 一致。表里主键没有 AUTO_INCREMENT，
 *       所以这个注解不能省，否则插入会报 {@code Field 'id' doesn't have a default value}。</li>
 *   <li><b>{@code createdAt}/{@code updatedAt} 由数据库默认值填充</b>（{@code DEFAULT CURRENT_TIMESTAMP(3)}
 *       与 {@code ON UPDATE CURRENT_TIMESTAMP(3)}）。MyBatis-Plus 默认只把非 null 字段写进
 *       INSERT/UPDATE，这里保持 null 就会走数据库默认值，不用额外写 MetaObjectHandler。</li>
 *   <li><b>{@code deleted} 是逻辑删除列</b>，由 {@code application-dev.yml} 里的
 *       {@code mybatis-plus.global-config.db-config.logic-delete-field: deleted} 全局接管，
 *       所以不需要 {@code @TableLogic} 注解。删库操作实际是 {@code UPDATE ... SET deleted=1}。</li>
 * </ul>
 *
 * <p><b>{@code password} 绝不出现在任何响应里</b>。本类不外泄到 Controller，
 * 出参一律走 {@code UserVO}（不含该字段）。不要图省事直接返回实体。
 */
@Data
@TableName("sys_user")
public class SysUser {

    /** 1 启用 / 0 禁用。禁用同时会逻辑删除并踢下线 */
    public static final int STATUS_ENABLED = 1;
    public static final int STATUS_DISABLED = 0;

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String username;

    /** BCrypt 哈希，不是明文。不要序列化到响应里 */
    private String password;

    private String nickname;

    /** 所属部门 → sys_dept.id。权限过滤的唯一输入 */
    private Long deptId;

    /** 角色码，逗号分隔，如 {@code USER,KB_ADMIN}。转换见 UserConverter */
    private String roles;

    private Integer status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    private Integer deleted;
}
