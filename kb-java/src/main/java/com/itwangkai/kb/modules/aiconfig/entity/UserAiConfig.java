package com.itwangkai.kb.modules.aiconfig.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * 每用户的 AI 凭据与模型选择，对应 V5__create_user_ai_config.sql。
 *
 * <p><b>这可能是整个工程里唯一持有"用户隐私 + 可直接计费"的实体</b>，所以它有三条
 * 与其它实体不同的约束：
 *
 * <ol>
 *   <li><b>它绝不外泄到 Controller</b>。出参一律走 {@code AiConfigVO}，
 *       里面只有打码提示 {@code apiKeyHint}。不要图省事直接返回实体 ——
 *       那样 {@code apiKeyCipher} 会跟着出去（虽然只是密文，但没有理由让它离开服务端）。
 *       这条与 {@code SysUser#password} 的规矩是同一个（见那个类的注释）。</li>
 *   <li><b>{@code apiKeyCipher} 标了 {@link ToString#Exclude}</b>：本类是 {@code @Data}，
 *       默认的 {@code toString()} 会带上全部字段。哪天有人 {@code log.debug("row={}", row)}
 *       排查问题，密文（甚至将来的明文）就进日志了。</li>
 *   <li><b>没有 {@code deleted} 字段，这是刻意的</b>。V5 迁移里没有这一列，
 *       所以也不会被 {@code mybatis-plus.global-config.db-config.logic-delete-field}
 *       接管 —— 手写 SQL 时**不要**给它补一个 {@code deleted = 0}，那会直接报列不存在。
 *       理由（为什么这张表不需要逻辑删除）写在 V5 的文件头。</li>
 * </ol>
 */
@Data
@TableName("user_ai_config")
public class UserAiConfig {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 所属用户 → {@code sys_user.id}。每人一份，唯一性由服务层保证（库里没有 UNIQUE 索引） */
    private Long userId;

    /** 供应商标识。仅用于回显与前端选预设 baseUrl，后端不按它分支 */
    private String provider;

    /** OpenAI 兼容的 API 根地址，末尾不带斜杠（写入前由服务层规整） */
    private String baseUrl;

    /** 对话/生成模型标识，可为空（表示用供应商默认） */
    private String chatModel;

    /** API Key 密文。{@code null} = 尚未配置。**不要打日志、不要进响应体** */
    @ToString.Exclude
    private String apiKeyCipher;

    /** 打码提示（如 {@code sk-****3f2a}），**唯一允许出到响应里的那一份** */
    private String apiKeyHint;

    /** 交给数据库默认值（{@code DEFAULT CURRENT_TIMESTAMP(3)}），实体里保持 null */
    private LocalDateTime createdAt;

    /**
     * 最后更新时间。<b>永远不由应用写入</b>，交给 MySQL 的
     * {@code ON UPDATE CURRENT_TIMESTAMP(3)}。
     *
     * <p>{@code updateStrategy = NEVER} 不能去掉 —— 原因与 {@code SysUser.updatedAt}
     * 完全一致（本项目的铁律：带 {@code updatedAt} 的实体都要标它）。这里多说一句
     * 本表特有的地方：保存配置走的是"先按 user_id 查出来、改几个字段、再 updateById 回去"，
     * 查出来的实体 {@code updatedAt} 一定非 null，不加注解就会把**旧值**显式写回，
     * ON UPDATE 永不触发 —— 表现就是"改了配置，updated_at 不动"。
     *
     * <p>H2 验不了这件事（它没有 ON UPDATE 语义），所以由
     * {@code tools/verify/user_ai_config.py} 在真库上验。
     */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime updatedAt;
}
