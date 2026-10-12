package com.itwangkai.kb.modules.kb.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 编辑知识库入参（文档 §3.3.4）。<b>字段全部可选，只更新传入的</b>。
 *
 * <p>约定与 {@code UserUpdateReq} 保持一致：<b>{@code null} 或空白 = 不修改</b>。
 * 代价是<b>没法把 {@code description} 清空</b>（空串被当作"没传"）——
 * 这是有意接受的一致性问题：两个模块用两套"空值语义"，调用方迟早会搞混，
 * 而清理描述这个需求不值得引入一套新约定。
 *
 * <p>不能改的字段：{@code ownerId}（创建人）与 {@code id}。
 * 换创建人会让"创建人隐含 MANAGE"这条权限规则变得不可解释。
 */
@Data
public class KbUpdateReq {

    @Size(min = 2, max = 64, message = "知识库名称长度需在 2~64 个字符")
    private String name;

    /**
     * 英文标识。不提供"清空自动生成"的能力：code 是给 Python 侧按标识选库用的，
     * 中途改掉会让已经配好 code 的外部调用方失效，要改就得显式传新值。
     */
    @Pattern(regexp = "^$|^[a-z0-9_-]{2,32}$",
            message = "code 只能是小写字母、数字、下划线、短横线，长度 2~32")
    private String code;

    @Size(max = 512, message = "描述不能超过 512 个字符")
    private String description;

    @Pattern(regexp = "^$|^(PRIVATE|INTERNAL)$", message = "visibility 只能是 PRIVATE 或 INTERNAL")
    private String visibility;

    /** 会触发 {@code needReindex} 提示（已有文档不会自动重切） */
    @Min(value = 200, message = "chunkSize 最小 200")
    @Max(value = 2000, message = "chunkSize 最大 2000")
    private Integer chunkSize;

    @Min(value = 0, message = "chunkOverlap 不能为负")
    private Integer chunkOverlap;

    /** 会触发 {@code needReindex} 提示 */
    @Size(max = 64, message = "embeddingModel 不能超过 64 个字符")
    private String embeddingModel;
}
