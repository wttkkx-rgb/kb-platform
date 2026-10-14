package com.itwangkai.kb.modules.user.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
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
 *   <li><b>{@code createdAt} 交给数据库默认值</b>（{@code DEFAULT CURRENT_TIMESTAMP(3)}）：
 *       INSERT 时实体里它是 null，而 MyBatis-Plus 默认只把非 null 字段写进语句，
 *       于是走数据库默认值，不用额外写 {@code MetaObjectHandler}。</li>
 *   <li><b>{@code updatedAt} 相反，必须带 {@code updateStrategy = NEVER}</b> ——
 *       理由见该字段上的注释。UPDATE 路径的实体是从库里查出来的，
 *       {@code updatedAt} 一定非 null，不加注解就会被显式写回旧值，
 *       数据库那边的 {@code ON UPDATE} 就永远不触发。</li>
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

    /**
     * 最后更新时间。<b>这个字段永远不由应用写入</b>，交给数据库的
     * {@code ON UPDATE CURRENT_TIMESTAMP(3)}。
     *
     * <p><b>{@code updateStrategy = NEVER} 不能去掉</b>，原因是 MySQL 的语义：
     * ON UPDATE 只在「该列没有出现在 SET 子句里」时才自动填值。而
     * {@code updateById(entity)} 会把实体里所有非 null 字段都写进 SET ——
     * 实体是从库里查出来的，{@code updatedAt} 一定非 null，于是它被显式写回
     * <b>旧值</b>，ON UPDATE 完全不生效，表现为"改了数据但 updated_at 不动"。
     *
     * <p>这不是理论风险：{@code UserServiceImpl.update / disable / resetPassword}
     * 与 {@code AuthServiceImpl.changePassword} 四条路径都是「先 selectById 查出来、
     * 改几个字段、再 updateById 回去」，全都会踩。
     * （H2 测不出来 —— 它没有 ON UPDATE 语义，所以只有真库验证能证明这件事，
     * 见 {@code tools/verify/password_flow.py} 末尾那条断言。）
     */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime updatedAt;

    private Integer deleted;
}
