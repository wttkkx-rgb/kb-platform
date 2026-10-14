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
 * @param myPermLevel <b>当前登录人对这个库的有效权限</b>：{@code MANAGE} / {@code WRITE} / {@code READ}。
 *
 *                    <p><b>这一项是对文档 §3.3.2 的契约补充</b>（文档的响应字段表里没有它）。
 *                    原因很具体：{@code GET /api/kb} 返回的是"我有权<b>访问</b>的库"，
 *                    而编辑 / 删除 / 加授权要的是该库的 <b>MANAGE</b> —— 这是两码事。
 *                    没有这个字段时前端只有两个选择，都糟：
 *                    <ul>
 *                      <li><b>误藏</b>：按 {@code ownerName} 猜权限 → 被授到 MANAGE 但不是创建人的人
 *                          看不到入口，连试都试不了；</li>
 *                      <li><b>误显示</b>：按钮一律显示 → 点了才被 403 拒。</li>
 *                    </ul>
 *                    所以宁可改契约：把"我对这个库是什么权限"直接下发。前端只拿它当**界面提示**
 *                    用，真正的闸门仍在后端（{@code requireManage}）—— 隐藏按钮不是安全措施。
 *
 *                    <p>取值来源见 {@code KbPermissionService#effectiveLevels}。
 *                    正常情况下不会是 null（列表本身是按可见性筛出来的）；
 *                    真出现 null 时前端按"无权限"处理，即隐藏写操作按钮。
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
                   String updatedAt,
                   String myPermLevel) {
}
