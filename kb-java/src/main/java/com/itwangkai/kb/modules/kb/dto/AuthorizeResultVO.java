package com.itwangkai.kb.modules.kb.dto;

import java.util.List;

/**
 * 批量授权结果（文档 §3.4.1 的 {@code data}）。
 *
 * <p>只有两个字段，和文档一致。<b>刻意没有加 {@code replacedCount} 之类"更好用"的字段</b>：
 * 这是公开契约，加字段的代价是前端与文档都得跟着动，
 * 而"清掉了多少条"属于运维关心的事，已经落在日志里了（见 {@code KbGrantServiceImpl}）。
 *
 * <p>{@code failedItems} 为空时序列化成 {@code []} 而不是 {@code null} ——
 * 前端拿 {@code data.failedItems.length} 判"要不要弹逐条提示"，
 * {@code null} 会让那句直接抛错。所以 Service 那边一律给空列表，不给 null。
 *
 * <p>注意这个接口<b>只要有一条成功就整体返回 200</b>，
 * 哪怕 {@code successCount} 是 0 也一样（全部失败但都是业务原因，不是传输失败）。
 * 真正会返回 10003 / 10004 的是"根本没权限/库不存在"，那是另一种性质。
 */
public record AuthorizeResultVO(int successCount, List<GrantFailedItem> failedItems) {
}
