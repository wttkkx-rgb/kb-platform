package com.itwangkai.kb.modules.kb.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 新建知识库入参（文档 §3.3.1）。
 *
 * <p>几个字段级约定的说明：
 *
 * <p><b>{@code code} 的正则里带了一个空的备选分支 {@code ^$}</b>。因为它是可选字段，
 * 前端把"没填"表示成空串是很常见的做法，而纯 {@code ^[a-z0-9_-]{2,32}$} 会把空串判为非法 ——
 * 用户什么都没填却收到"code 格式不正确"，很难理解。空串在 Service 里会被当成"没传"处理，
 * 自动生成一个。
 *
 * <p><b>{@code chunkOverlap} 与 {@code chunkSize} 的大小关系没法用单字段注解表达</b>
 * （要在两个字段之间比），所以那条校验在 {@code KbServiceImpl} 里做。它必须做：
 * 重叠长度 ≥ 切片长度是取不出有效切片的，会在 Python 侧表现为死循环或空结果，
 * 而且报错点离真正的原因很远。
 */
@Data
public class KbCreateReq {

    @NotBlank(message = "知识库名称不能为空")
    @Size(min = 2, max = 64, message = "知识库名称长度需在 2~64 个字符")
    private String name;

    /** 英文标识，不传（或传空串）由服务端生成 */
    @Pattern(regexp = "^$|^[a-z0-9_-]{2,32}$",
            message = "code 只能是小写字母、数字、下划线、短横线，长度 2~32")
    private String code;

    @Size(max = 512, message = "描述不能超过 512 个字符")
    private String description;

    /** {@code PRIVATE}（默认）/ {@code INTERNAL} */
    @Pattern(regexp = "^$|^(PRIVATE|INTERNAL)$", message = "visibility 只能是 PRIVATE 或 INTERNAL")
    private String visibility;

    @Min(value = 200, message = "chunkSize 最小 200")
    @Max(value = 2000, message = "chunkSize 最大 2000")
    private Integer chunkSize;

    @Min(value = 0, message = "chunkOverlap 不能为负")
    private Integer chunkOverlap;

    @Size(max = 64, message = "embeddingModel 不能超过 64 个字符")
    private String embeddingModel;
}
