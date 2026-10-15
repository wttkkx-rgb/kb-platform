package com.itwangkai.kb.modules.chat.dto;

import java.util.List;

/**
 * 检索调试响应（文档 §3.6.6 的 {@code data}）。
 *
 * <p><b>只检索不生成</b>：这既是开发调试工具，也是"权限隔离确实生效"的演示入口。
 *
 * @param segments      召回结果。<b>空列表是正常结果</b>（没召回 / 被权限过滤掉），不是错误
 * @param costMs        Python 侧检索耗时。走 Java 侧短路时是 {@code 0}
 * @param filterSummary 实际生效的权限过滤条件
 */
public record RetrieveDebugVO(List<RetrievedSegmentVO> segments,
                              long costMs,
                              FilterSummaryVO filterSummary) {
}
