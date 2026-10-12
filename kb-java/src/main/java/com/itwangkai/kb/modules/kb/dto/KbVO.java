package com.itwangkai.kb.modules.kb.dto;

/**
 * 知识库列表项（文档 §3.3.2 的 {@code data.list[]}）。
 *
 * <p><b>ID 全部用 String</b>，理由同 {@code UserVO}：19 位雪花 ID 超过 JS 的
 * {@code Number.MAX_SAFE_INTEGER}，直接给数字会被前端悄悄改掉末尾几位。
 *
 * <p><b>不返回 {@code chunkSize} 等切片参数</b>：列表是给人看的，
 * 切片参数只有编辑页才需要，放在详情里。列表项少几个字段，一页 10 行就少几十个键。
 *
 * @param id          知识库 ID
 * @param name        名称
 * @param code        英文标识
 * @param description 描述
 * @param visibility  可见性 {@code PRIVATE} / {@code INTERNAL}
 * @param docCount    文档总数
 * @param readyCount  已就绪文档数（{@code docCount - readyCount} 即"未处理"）
 * @param chunkCount  切片总数
 * @param ownerName   创建人昵称；创建人已被删除时为 {@code null}
 * @param updatedAt   最后更新时间，ISO-8601 带时区
 */
public record KbVO(String id,
                   String name,
                   String code,
                   String description,
                   String visibility,
                   Long docCount,
                   Long readyCount,
                   Long chunkCount,
                   String ownerName,
                   String updatedAt) {
}
