package com.itwangkai.kb.modules.kb.dto;

/**
 * 知识库详情（文档 §3.3.3：3.3.1 的全部配置字段 + 3.3.2 的统计字段）。
 *
 * <p>单独一个 record 而不是复用 {@link KbVO} 加上可选字段：
 * 详情的字段是<b>必有的</b>，列表项里的切片参数则是"不该有"。合成一个类之后，
 * 两种响应的实际形状只能靠注释区分，前端拿到的 JSON 也会多出一堆 null。
 *
 * <p>{@code needReindex} 不在这里 —— 只有编辑接口的响应才需要它（见 §3.3.4），
 * 放进来会让"读详情"也带一个跟读操作无关的字段。
 *
 * @param id             知识库 ID
 * @param name           名称
 * @param code           英文标识
 * @param description    描述
 * @param visibility     可见性
 * @param chunkSize      切片长度
 * @param chunkOverlap   切片重叠长度
 * @param embeddingModel 向量模型标识；{@code null} = 沿用服务端配置
 * @param ownerId        创建人 ID
 * @param ownerName      创建人昵称；创建人已删除时为 {@code null}
 * @param docCount       文档总数
 * @param readyCount     已就绪文档数
 * @param chunkCount     切片总数
 * @param createdAt      创建时间，ISO-8601 带时区
 * @param updatedAt      最后更新时间，ISO-8601 带时区
 */
public record KbDetailVO(String id,
                         String name,
                         String code,
                         String description,
                         String visibility,
                         Integer chunkSize,
                         Integer chunkOverlap,
                         String embeddingModel,
                         String ownerId,
                         String ownerName,
                         Long docCount,
                         Long readyCount,
                         Long chunkCount,
                         String createdAt,
                         String updatedAt) {
}
