package com.itwangkai.kb.modules.perm.dto;

import lombok.Data;

/**
 * 「某用户在某知识库上的有效权限」查询的<b>数据库行</b>
 * （{@code KbPermissionMapper.xml} 的 {@code selectPermLevels} 的 resultType）。
 *
 * <p>它把两类信息装在一行里：
 * <ul>
 *   <li>{@code kbId} / {@code ownerId} / {@code visibility} —— 来自 {@code kb_info}，
 *       一次查询就够，不用再回表；</li>
 *   <li>{@code permLevel} —— 来自 {@code kb_grant} 里<b>命中当前用户</b>的那条授权，
 *       <b>可能为 null</b>：SQL 用的是 LEFT JOIN，一个授权都没命中的库也会有一行，
 *       靠 null 表示"没有任何授权覆盖到我"。</li>
 * </ul>
 *
 * <p><b>为什么不让 SQL 直接算出"最终级别"。</b> 有两条路都不能走：
 * <ol>
 *   <li>{@code MAX(perm_level)}：级别之间的包含关系是 <b>MANAGE ⊃ WRITE ⊃ READ</b>，
 *       而字母序里 {@code 'W' > 'M'} —— {@code MAX} 会把 WRITE 当成比 MANAGE 高。
 *       "看着对、偶尔错"的那种错，最难看。</li>
 *   <li>{@code CASE WHEN perm_level = 'MANAGE' THEN 3 ...}：那就等于把级别表
 *       又抄进了 SQL，改枚举要改两处。放在 Java 侧只有一处。</li>
 * </ol>
 *
 * <p>所以这里只负责"把原始事实搬回来"，级别比较在
 * {@code KbPermissionServiceImpl} 里做。
 *
 * <p>一个库可能返回<b>多行</b>（同时被"用户授权"和"部门授权"覆盖），
 * 调用方必须自己去重取最高级。
 */
@Data
public class KbPermLevelRow {

    /** 知识库 ID */
    private Long kbId;

    /** 创建人 ID。等于当前用户时直接算 MANAGE（创建人天然是管理员） */
    private Long ownerId;

    /** 可见性 {@code PRIVATE} / {@code INTERNAL}。INTERNAL 只算 READ */
    private String visibility;

    /** 命中当前用户的那条授权的级别；没有授权命中时为 null */
    private String permLevel;
}
