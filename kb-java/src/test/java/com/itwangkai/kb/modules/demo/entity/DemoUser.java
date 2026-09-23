package com.itwangkai.kb.modules.demo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 冒烟测试用的实体，只为验证 MyBatis-Plus × Spring Boot 4 的链路是否打通。
 *
 * <p>不是业务表，不参与任何正式功能；验证完成后可整包删除
 * {@code modules/demo} 与 {@code MybatisPlusBoot4SmokeTest}。
 */
@Data
@TableName("demo_user")
public class DemoUser {

    /** 主键自增，交给数据库生成 */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("username")
    private String username;

    /** 驼峰 → 下划线由 MyBatis-Plus 的 map-underscore-to-camel-case 处理 */
    @TableField("display_name")
    private String displayName;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
