package com.itwangkai.kb.modules.kb.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 授权列表的<b>数据库行</b>（{@code KbGrantMapper.xml} 的 resultType）。
 *
 * <p>和 {@link KbListRow} 同理：行保持库里的形状（ID 是 {@code Long}），
 * 转 {@code String} 交给 {@code KbConverter}，不赌 MyBatis 的 record 构造器映射。
 *
 * <p><b>这里只有主体 ID，没有主体名。</b> 名字由 Service 侧去问
 * {@code DeptService} / {@code UserService} 拿，而不是在 SQL 里 join {@code sys_dept}
 * 和 {@code sys_user} —— 原因是 {@code kb_grant.subject_type} 是多态外键，
 * 一条 SQL 里要"按 type 决定 join 哪张表"，只能写成
 * {@code LEFT JOIN sys_dept d ON ... AND type='DEPT' LEFT JOIN sys_user u ON ... AND type='USER'}
 * 再 {@code COALESCE}，既难读也难改。文档 §5.3 本来就要求跨模块走 Service 接口。
 */
@Data
public class KbGrantRow {

    private Long id;
    private String subjectType;
    private Long subjectId;
    private String permLevel;
    private Integer includeSubDept;
    private Long grantedBy;
    private LocalDateTime grantedAt;
}
