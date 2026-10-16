package com.itwangkai.kb.modules.internal.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * {@code #37 POST /internal/ai/callback/retrieval-log} 的请求体（文档 §3.7.2）。
 *
 * <p><b>校验策略：能一眼判定的非法值一律 10001 拒收，只是"可能不好看"的值收下并记 WARN。</b>
 * 这条线是照着"这个字段对 bad case 复盘有多重要"划的：
 * <ul>
 *   <li>{@code question} / {@code hit} / {@code rejected} / {@code latencyMs} ——
 *       文档标"必填"，而且它们就是复盘的主体（问的是什么、有没有召回、答没答、多慢）。
 *       缺了这条日志就没有意义，直接 10001。</li>
 *   <li>{@code latencyMs} 另外要求非负：它是聚合指标（平均/分位延迟），
 *       一个负数会把整个统计带偏，而"必填字段填了个负数"一定是调用方的真 bug。</li>
 *   <li>{@code traceId} / {@code sessionId} / {@code messageId} / {@code kbId} /
 *       {@code topScore} / {@code segmentIds} 全是辅助字段 —— 任何一个不合法都<b>不拒收</b>，
 *       服务层各自降级（详见实现类）。运维上宁可要一条 traceId 对不上的日志，
 *       也不要空手。</li>
 * </ul>
 *
 * <p><b>{@code traceId} 为什么不加 {@code @NotBlank}。</b> 文档把它标成必填，
 * 但 §1.2 又规定了 {@code X-Trace-Id} 是通用请求头 —— 同一个值有两个合法来源。
 * 加 {@code @NotBlank} 会让"只带了头、没写进 body"的 Python 直接 400，
 * 而那条日志本来是完全可用的。所以这里收下可选值，取值优先级在服务层定。
 * 这条取舍记在待定项 ⑦。
 */
@Data
public class RetrievalLogReq {

    /** 链路 ID。为空则回落到请求头 {@code X-Trace-Id}（同一次调用两者通常相等） */
    private String traceId;

    /** 会话 ID。文档标 string，列是 BIGINT —— 转换失败按 null 落库，不拒收 */
    private String sessionId;

    /** 消息 ID。同上 */
    private String messageId;

    /**
     * 本次检索覆盖的知识库 ID。<b>可选</b>，由 V4 迁移新增的列接收。
     *
     * <p><b>为什么是 {@code String} 而不是 {@code Long}</b>：与 {@code sessionId} /
     * {@code messageId} 同理 —— 雪花 ID 超出 JS 安全整数范围，两侧约定用字符串传。
     * 服务层做宽容转换：解析不了就存 {@code NULL} 并记 WARN，不拒收。
     *
     * <p><b>为什么不校验"这个库存不存在"</b>：这条链路是 append-only 的日志，
     * 为一个辅助字段去查一次库（多一次 RTT、还把日志写入和 kb_info 的可用性绑在一起）
     * 不值得。真要出现指向已删库的日志，它也不会污染统计 ——
     * {@code §3.3.6} 的查询是 {@code kb_id IN (可见库列表)}，对不上号的天然被排除。
     *
     * <p><b>不给它加 {@code @NotNull}</b>：缺了它的日志仍然能回答"问了什么、有没有召回、
     * 答没答、多慢"，只是不能被按库统计（见 V4 注释里那条"宁可漏统计也不猜"）。
     */
    private String kbId;

    @NotBlank(message = "question 不能为空")
    private String question;

    @NotNull(message = "hit 不能为空")
    private Boolean hit;

    @NotNull(message = "rejected 不能为空")
    private Boolean rejected;

    /** 召回最高分。超出 {@code 0~1} 时按 null 落库（写进 DECIMAL(6,5) 会直接报错） */
    private BigDecimal topScore;

    /** 命中片段 ID。为空数组或 null 都按 {@code NULL} 落库 */
    private List<String> segmentIds;

    @NotNull(message = "latencyMs 不能为空")
    @PositiveOrZero(message = "latencyMs 不能为负")
    private Integer latencyMs;
}
