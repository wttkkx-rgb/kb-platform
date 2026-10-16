package com.itwangkai.kb.modules.internal.service.impl;

import com.itwangkai.kb.common.trace.TraceId;
import com.itwangkai.kb.modules.internal.dto.RetrievalLogReq;
import com.itwangkai.kb.modules.internal.entity.AiRetrievalLog;
import com.itwangkai.kb.modules.internal.mapper.AiRetrievalLogMapper;
import com.itwangkai.kb.modules.internal.service.RetrievalLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;

/**
 * {@link RetrievalLogService} 的实现。
 *
 * <p><b>这个类从头到尾只有一条主线：把一行日志尽量完整地写进去。</b>
 * 每个"降级"分支都是同一个取舍的不同表现 —— 对一个辅助字段的校验失败，
 * 绝不升级成"整条日志丢弃"。理由很实在：这张表是"每周复盘 bad case"的唯一数据源，
 * 而 bad case 恰恰和异常数据高度相关（分数超范围、ID 类型不对、traceId 格式怪）——
 * 越是想复盘的那次检索，越容易被严格校验挡在门外。
 *
 * <p>唯一例外是 {@code question} 超长：{@code VARCHAR(2000)} 装不下，
 * 只能截断（不能存，也不能丢，所以选了留下前半段 + WARN）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetrievalLogServiceImpl implements RetrievalLogService {

    /** {@code ai_retrieval_log.question VARCHAR(2000)}，与 §3.6.5 的问题长度上限一致 */
    private static final int QUESTION_MAX = 2000;

    private static final BigDecimal SCORE_MIN = BigDecimal.ZERO;
    private static final BigDecimal SCORE_MAX = BigDecimal.ONE;

    private final AiRetrievalLogMapper aiRetrievalLogMapper;

    /** Jackson 3（{@code tools.jackson.databind}，Boot 4 的默认 JSON 库） */
    private final ObjectMapper objectMapper;

    @Override
    public void save(RetrievalLogReq req) {
        AiRetrievalLog row = new AiRetrievalLog();
        row.setTraceId(resolveTraceId(req.getTraceId()));
        row.setSessionId(parseIdLeniently(req.getSessionId(), "sessionId"));
        row.setMessageId(parseIdLeniently(req.getMessageId(), "messageId"));
        row.setKbId(parseIdLeniently(req.getKbId(), "kbId"));
        row.setQuestion(normalizeQuestion(req.getQuestion()));
        row.setHit(req.getHit());
        row.setRejected(req.getRejected());
        row.setTopScore(normalizeScore(req.getTopScore()));
        row.setSegmentIds(toJsonArray(req.getSegmentIds()));
        row.setLatencyMs(req.getLatencyMs());

        aiRetrievalLogMapper.insert(row);

        // 用 debug 而不是 info：检索是高频动作，一问一答至少一条，info 会把业务日志淹掉。
        // 需要按 traceId 追时本来就用 traceId 检索，不依赖这里。
        log.debug("检索日志已落库 traceId={} kbId={} hit={} rejected={} topScore={} latencyMs={}",
                row.getTraceId(), row.getKbId(), row.getHit(), row.getRejected(),
                row.getTopScore(), row.getLatencyMs());
    }

    /**
     * 定 {@code trace_id}。优先级：body → 请求头（经 {@code TraceIdFilter} 落进 MDC）→ 现生成。
     *
     * <p>为什么以 body 为准：{@code §3.7.2} 的字段表把它列成 <b>body 字段</b>，
     * 而头是 {@code §1.2} 的通用约定。两边都在时，body 是 Python 明确表达"这次检索属于哪条链路"
     * 的地方 —— 比如一次浏览器请求触发了两次检索，头里的值是同一个、body 里的才能区分。
     * （这条取舍记在待定项 ⑦，等 Python 侧定了口径再收。）
     *
     * <p>为什么要给 body 的值做 {@code sanitize}：它同样是外部输入，而它会被<b>写进数据库</b>，
     * 列宽 64。不校验的话，一个超长的 traceId 会让 {@code INSERT} 直接报
     * "Data too long" —— 一条日志因为一个辅助字段写不进去，正是这个类要避免的事。
     */
    private static String resolveTraceId(String fromBody) {
        String sanitized = TraceId.sanitize(fromBody);
        if (sanitized != null) {
            return sanitized;
        }
        if (StringUtils.hasText(fromBody)) {
            // 不打印原值：它可能正是用来伪造日志/撑爆字段的内容
            log.warn("回调带的 traceId 不合规（长度={}），改用请求头 {} 里的值",
                    fromBody.length(), TraceId.HEADER);
        }
        String current = TraceId.current();
        if (current != null) {
            return current;
        }
        // 理论上到不了：TraceIdFilter 是最高优先级的过滤器，任何 HTTP 请求都会带上。
        // 留着是因为 trace_id 是 NOT NULL —— 真出现（比如将来从非请求线程调用）
        // 宁可补一个随机值并对不上链路，也不能因此抛异常把日志丢掉。
        String generated = TraceId.generate();
        log.warn("既没有可用的 body.traceId 也没有请求上下文，本次检索日志补一个随机 traceId={}，"
                + "它无法与任何请求链路对应", generated);
        return generated;
    }

    /**
     * {@code sessionId} / {@code messageId} 的宽容转换（{@code §3.7.2} 给 string、列是 BIGINT）。
     *
     * <p>非数字时<b>存 null 而不是拒收</b>：这两个字段只用于"顺着日志回看那次会话"，
     * 缺了它们那条日志仍然能回答"问了什么、有没有召回、答没答、多慢"。
     */
    private static Long parseIdLeniently(String raw, String field) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("检索日志的 {} 不是数字（长度={}），按 null 落库；"
                            + "§3.7.2 把它标成 string 而列是 BIGINT，两边口径要统一（见待定项）",
                    field, raw.length());
            return null;
        }
    }

    /**
     * {@code question} 的归一化。
     *
     * <p><b>只做 trim 与截断，刻意不做别的。</b> §3.7.2 要求"入库前做归一化，供缓存 key
     * 与频次聚合"，但<b>没说在哪一侧做、规则是什么</b>（待定项 ⑤）。这里如果擅自去掉标点、
     * 统一大小写，Python 侧拿来做缓存 key 的口径就可能与 Java 落库的口径不一致 ——
     * 表现为"同一个问题在 topQueries 里分成两组、缓存又各算各的"。
     * 所以只做"两侧都无争议"的两件事：
     * <ol>
     *   <li>去掉首尾空白（{@code "  年假几天 "} 与 {@code "年假几天"} 显然是同一个问题）；</li>
     *   <li>截断到列宽 2000 —— 超长只能截，否则 {@code INSERT} 报 "Data too long"，
     *       整条日志丢掉。截断后的前缀仍能参与频次聚合。</li>
     * </ol>
     * 归一化规则一旦与 Python 敲定，改这一个方法即可。
     */
    private static String normalizeQuestion(String raw) {
        String trimmed = raw.trim();
        if (trimmed.length() <= QUESTION_MAX) {
            return trimmed;
        }
        log.warn("检索日志的 question 超长（{} 字符）已截断到 {}；"
                        + "§3.6.5 的问题上限也是 2000，超长说明调用方绕过了校验",
                trimmed.length(), QUESTION_MAX);
        return trimmed.substring(0, QUESTION_MAX);
    }

    /**
     * {@code topScore} 的范围校验。
     *
     * <p>超出 {@code 0~1} 时按 {@code null} 落库并 WARN，<b>不拒收、也不钳到边界</b>：
     * <ul>
     *   <li>不拒收 —— 分数超范围往往意味着"Python 换了相似度算法"，
     *       而那正是需要复盘的东西，把日志拒掉就什么都看不到了；</li>
     *   <li>不钳到 1 —— 那会伪造出一个"完美命中"，比空着危险得多；</li>
     *   <li>不硬存 —— {@code DECIMAL(6,5)} 最大 9.99999，而 RAG 的原始点积分
     *       轻易就超过它，硬存的结果是 {@code INSERT} 报错、整条日志丢掉。</li>
     * </ul>
     * 原始值在 WARN 里打出来了，对照 Python 侧日志能还原。
     */
    private static BigDecimal normalizeScore(BigDecimal raw) {
        if (raw == null) {
            return null;
        }
        if (raw.compareTo(SCORE_MIN) < 0 || raw.compareTo(SCORE_MAX) > 0) {
            log.warn("检索日志的 topScore={} 超出 §3.7.2 约定的 0~1，按 null 落库", raw);
            return null;
        }
        return raw;
    }

    /**
     * {@code segmentIds} → JSON 文本。
     *
     * <p>用 {@code ObjectMapper} 而不是手写 {@code "[\"" + x + "\"]"}：片段 ID 里出现引号、
     * 反斜杠、emoji 都有可能（它们是"字符串数组"），手拼必然漏转义，
     * 而漏了转义的后果是 MySQL 报 JSON 语法错误、日志整条丢掉。
     *
     * <p>空集合与 {@code null} 都落 {@code NULL}：{@code []} 和 {@code NULL} 在
     * "有没有命中片段"这个问题上语义相同，而 {@code hit=false} 已经把"没命中"说清楚了，
     * 没必要在库里留两种表示。
     */
    private String toJsonArray(List<String> segmentIds) {
        if (segmentIds == null || segmentIds.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(segmentIds);
        } catch (RuntimeException e) {
            // 序列化失败只可能是"元素本身不是可序列化的字符串"这类构造问题。
            // 这里捕获 RuntimeException 而不是具体异常：这条链路上任何序列化错误
            // 都不该升级成 500（一条日志写不进去而已），而具体类型随 Jackson 版本改过。
            log.warn("检索日志的 segmentIds 序列化失败（{} 个元素），按 null 落库：{}",
                    segmentIds.size(), e.getMessage());
            return null;
        }
    }
}
