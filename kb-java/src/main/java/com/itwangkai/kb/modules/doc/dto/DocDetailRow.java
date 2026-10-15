package com.itwangkai.kb.modules.doc.dto;

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 文档详情的数据库行 = 列表行 + 详情独有的那几列（文档 §3.5.6）。
 *
 * <p>{@code KbDocMapper.xml} 的 {@code selectDetailById} 用它做 resultType。
 * MyBatis 按 setter 名做自动映射，父类继承来的 setter 一样认，所以继承在这里是安全的
 * （不是"靠约定"，是 MyBatis 的 {@code Reflector} 会把继承来的方法一并收进去）。
 * {@code @EqualsAndHashCode(callSuper = true)} 不能去掉：只写在子类上会让 Lombok 报警告，
 * 而且比较两个 row 时会漏掉父类字段。
 *
 * <p><b>刻意不含 {@code ossKey} / {@code ossUrl}</b>。§3.5.6 的原话是
 * "增加 {@code ossUrl}（内部地址，**不下发**）" —— 既然不下发，那<b>最安全的做法是根本别查回来</b>。
 * 查回来再在 VO 里"记得别放进去"，是一个靠人记住的约定；不查则是结构上不可能泄漏。
 * 将来 §3.5.10 要发预签名 URL 时，由那一个接口自己去取 {@code oss_key} 再签名，
 * 也不经过这里。
 *
 * <p>这几个字段<b>全部允许为 null</b>：{@code page_count} 对非分页文档本来就是 null；
 * 上传/解析链路（{@code infra/oss} + Python）还没接入，所以另外几个现在也没有写入方
 * （见待定项 ⑨）。DTO 如实映射，不在这里替它们编默认值。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class DocDetailRow extends DocListRow {

    /** 索引版本号，重建索引时递增。也是 {@code #36} 回调的幂等判据 */
    private Integer indexVersion;

    /** 原文档页数，非分页文档为 null */
    private Integer pageCount;

    /** 是否走 OCR：1 / 0 */
    private Integer ocr;

    private Integer headingPathCount;

    /** 逗号分隔标签 */
    private String tags;

    /** 业务自定义元数据的 JSON 文本 */
    private String extraMeta;
}
