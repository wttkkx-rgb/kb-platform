package com.itwangkai.kb.modules.kb.service.impl;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.kb.dto.DocStatusCountRow;
import com.itwangkai.kb.modules.kb.dto.KbStatsQuery;
import com.itwangkai.kb.modules.kb.dto.KbStatsVO;
import com.itwangkai.kb.modules.kb.dto.RetrievalAggRow;
import com.itwangkai.kb.modules.kb.dto.RetrievalTopQueryRow;
import com.itwangkai.kb.modules.kb.dto.RetrievalTrendRow;
import com.itwangkai.kb.modules.kb.dto.StatsTopQueryVO;
import com.itwangkai.kb.modules.kb.dto.StatsTrendPointVO;
import com.itwangkai.kb.modules.kb.mapper.KbStatsMapper;
import com.itwangkai.kb.modules.kb.service.KbStatsService;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link KbStatsService} 的实现。
 *
 * <p>这个类的形状是"一圈解析 + 三次聚合 + 一次补零"，没有事务、没有写操作。
 * 值得记下来的是几处<b>看起来可以省略、省了就会出错</b>的地方：
 * <ol>
 *   <li><b>空范围必须在查库之前短路。</b> {@code kb_id IN ()} 是语法错误不是零行。</li>
 *   <li><b>比率的分母要判 0。</b> 新库的第二天、刚上线的那天、没人提问的那一周，
 *       分母都是 0。</li>
 *   <li><b>P95 的名次用整数算</b>（{@code ceil(95n/100)}），不用
 *       {@code Math.ceil(0.95 * n)} —— 后者在二进制浮点下不是精确的 0.95，
 *       某些 n 上会多 1，表现成"偶尔取错一位"。</li>
 *   <li><b>{@code trend} 要补零。</b> 详见 {@link StatsTrendPointVO}。</li>
 *   <li><b>零行时三个 {@code SUM} 是 {@code NULL} 而不是 0</b>，收下来必须兜底。</li>
 * </ol>
 *
 * <p><b>为什么时间范围上限是 366 天</b>：{@code trend} 是按天补零的，
 * 不加上限时 {@code ?from=1900-01-01} 会让一个请求生成四万多个点、
 * 同时让四条聚合 SQL 扫全表。366 是"含闰年的整年"，够画年度视图。
 * 超过就 {@code 10001}，让调用方自己分成几次请求 —— 这比默默截断好，
 * 截断的统计会被人当成真的。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbStatsServiceImpl implements KbStatsService {

    /** 不传 {@code from} 时的默认窗口长度：含今天在内的 7 个自然日（文档 §3.3.6） */
    static final int DEFAULT_RANGE_DAYS = 7;

    /** 窗口长度上限，见类注释 */
    static final int MAX_RANGE_DAYS = 366;

    /** {@code §3.3.6} 的 "Top 20" */
    static final int TOP_QUERY_LIMIT = 20;

    /** 三个比率的小数位。理由见 {@link KbStatsVO} 的类注释 */
    private static final int RATE_SCALE = 4;

    /** P95 的百分位，写成整数是为了用整数运算算名次（见类注释） */
    private static final long P95_NUMERATOR = 95;
    private static final long P95_DENOMINATOR = 100;

    private final KbPermissionService permissionService;

    private final KbStatsMapper kbStatsMapper;

    @Override
    public KbStatsVO stats(KbStatsQuery query) {
        LoginUser current = UserContext.require();
        String rawKbId = query == null ? null : query.getKbId();
        String rawFrom = query == null ? null : query.getFrom();
        String rawTo = query == null ? null : query.getTo();

        // 先解析（参数错就 10001，不该先花时间查库），再判权限，最后才聚合。
        List<Long> scope = resolveScope(current, rawKbId);
        Range range = resolveRange(rawFrom, rawTo);

        if (scope.isEmpty()) {
            // 走到这儿只有一种情况：没传 kbId 且这个用户一个可见库都没有。
            // （传了 kbId 的话 resolveScope 要么抛 10003，要么返回单元素列表。）
            log.debug("统计看板：用户没有任何可见知识库 userId={}", current.id());
            return KbStatsVO.empty(zeroTrend(range));
        }

        // ---- 文档覆盖率 ----
        DocStatusCountRow docRow = kbStatsMapper.countDocByStatus(scope);
        long docCount = nullSafe(docRow == null ? null : docRow.getDocCount());
        long readyCount = nullSafe(docRow == null ? null : docRow.getReadyCount());

        // ---- 检索指标 ----
        RetrievalAggRow agg = kbStatsMapper.selectAgg(scope, range.start(), range.endExclusive());
        long total = nullSafe(agg == null ? null : agg.getTotal());
        long hitCount = nullSafe(agg == null ? null : agg.getHitCount());
        long rejectCount = nullSafe(agg == null ? null : agg.getRejectCount());
        int avgLatencyMs = agg == null || agg.getAvgLatency() == null
                ? 0
                : (int) Math.round(agg.getAvgLatency());

        KbStatsVO vo = new KbStatsVO(
                rate(readyCount, docCount),
                rate(hitCount, total),
                rate(rejectCount, total),
                avgLatencyMs,
                resolveP95(scope, range, total),
                buildTrend(scope, range),
                topQueries(scope, range));

        log.debug("统计看板 userId={} 库数={} 窗口=[{}, {}) 文档={}/{} 检索={} 命中={} 拒答={} P95={}",
                current.id(), scope.size(), range.fromDate(), range.toDate(),
                readyCount, docCount, total, hitCount, rejectCount, vo.p95LatencyMs());
        return vo;
    }

    // ------------------------------------------------------------------
    // 参数解析
    // ------------------------------------------------------------------

    /**
     * 定统计范围：不传 {@code kbId} → 全部可见库；传了 → 必须先有 READ。
     *
     * <p><b>与 {@code DocServiceImpl#resolveScope} 同口径</b>：对"库不存在"和"无权"
     * 都抛 {@code 10003}，不区分 10004 / 10003。理由也一样 —— 这里的 {@code kbId}
     * 是<b>过滤条件</b>而不是资源定位符，条件无效时最自然的回答是"这个条件你无权使用"。
     * 两个按范围过滤的接口如果给出两套码，前端就得写两套分支。
     *
     * <p>这个码也顺带堵住了"用统计接口探测某个 ID 存不存在"这条路：
     * 无权和不存在的回答一模一样。
     */
    private List<Long> resolveScope(LoginUser user, String rawKbId) {
        String raw = trimToNull(rawKbId);
        if (raw == null) {
            return permissionService.accessibleKbIds(user);
        }
        Long kbId = IdUtils.parseLong(raw, "知识库 ID");
        permissionService.requireRead(user, kbId);
        return List.of(kbId);
    }

    /**
     * 定时间窗口，并换算成 {@code [start, endExclusive)} 的半开区间。
     *
     * <p><b>为什么用半开区间</b>：{@code created_at} 是 {@code DATETIME(3)}，
     * "包含结束日期"没有干净的写法（见 XML 头部的第 2 条）。{@code to} 是给人和前端看的
     * 「到哪天为止」，换算成数据库用的边界时把它 {@code +1 天} 放到 0 点，
     * 最后一天就完整地落在窗口里了。
     *
     * <p><b>默认值先定 {@code to} 再推 {@code from}</b>：只传 {@code to} 时，
     * 默认的 {@code from} 应该是 {@code to} 往前 6 天，而不是"今天往前 6 天" ——
     * 后者的窗口可能整个落在 {@code to} 之后，返回一堆 0 让人以为没数据。
     */
    private static Range resolveRange(String rawFrom, String rawTo) {
        LocalDate to = trimToNull(rawTo) == null
                ? LocalDate.now()
                : parseDate(rawTo, "to");
        LocalDate from = trimToNull(rawFrom) == null
                ? to.minusDays(DEFAULT_RANGE_DAYS - 1L)
                : parseDate(rawFrom, "from");

        if (from.isAfter(to)) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "from 不能晚于 to：" + from + " > " + to);
        }
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        if (days > MAX_RANGE_DAYS) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "时间范围过长（" + days + " 天），最多 " + MAX_RANGE_DAYS + " 天");
        }
        return new Range(from, to, from.atStartOfDay(), to.plusDays(1).atStartOfDay());
    }

    /**
     * 解析 {@code yyyy-MM-dd}。
     *
     * <p><b>为什么不用 {@code LocalDate.parse} 的宽容模式（{@code SMART}/{@code LENIENT}）</b>：
     * {@code 2026-13-45} 这类值在宽容模式下会被"顺延"成某一天，于是用户以为自己在查 12 月，
     * 实际拿到的是别的月份的数据 —— 一个错得看不出来的参数。宁可 {@code 10001}。
     */
    private static LocalDate parseDate(String raw, String field) {
        String value = raw.trim();
        try {
            return LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException e) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    field + " 不是合法的 ISO-8601 日期（yyyy-MM-dd）：" + raw);
        }
    }

    // ------------------------------------------------------------------
    // 指标计算
    // ------------------------------------------------------------------

    /**
     * nearest-rank 的 P95。
     *
     * <p><b>名次用整数算</b>：{@code ceil(95 × n / 100)}。
     * 写成 {@code (int) Math.ceil(0.95 * n)} 是同一个公式，但 {@code 0.95} 在二进制浮点里
     * 不是精确值（{@code 0.949999999999999955…}），乘出来偶尔会比真值小一点点，
     * 而 {@code ceil} 恰好把这一点点放大成"整整差一位"。整数运算没有这个问题。
     *
     * <p><b>取的是真实观测值，不做插值</b>，理由见 {@link KbStatsVO#p95LatencyMs()}。
     *
     * @param total 窗口内的检索次数（{@code selectAgg} 已经拿到，不用再 COUNT）
     */
    private int resolveP95(List<Long> scope, Range range, long total) {
        if (total <= 0) {
            return 0;
        }
        long rank = (P95_NUMERATOR * total + P95_DENOMINATOR - 1) / P95_DENOMINATOR;
        // rank 恒在 [1, total] 内（0.95n 向上取整不会超过 n），offset 是 0 基
        int offset = (int) Math.min(rank, total) - 1;
        Integer value = kbStatsMapper.selectLatencyAtOffset(scope, range.start(), range.endExclusive(), offset);
        // 理论到不了（offset 已被夹住），但这是第二个查询、跨了一次事务边界：
        // 假如 offset 那行在两次查询之间被删掉了（日志表虽 append-only，也不该赌），
        // 返回 0 比抛 NPE 合理 —— 一个统计接口不该 500。
        return value == null ? 0 : value;
    }

    /**
     * 按天出序列，<b>范围内每一天一个点</b>，没有请求的那天补 0。
     *
     * <p>用 {@code Map} 做一次左连接：拿 SQL 回来的稀疏行建索引，再按日期顺序走一遍
     * 完整区间去取。区间长度已在 {@link #resolveRange} 里卡到 366 天以内，
     * 所以这个循环不会失控。
     */
    private List<StatsTrendPointVO> buildTrend(List<Long> scope, Range range) {
        List<RetrievalTrendRow> rows = kbStatsMapper.selectTrend(scope, range.start(), range.endExclusive());
        Map<LocalDate, RetrievalTrendRow> byDate = new HashMap<>();
        for (RetrievalTrendRow row : rows) {
            if (row.getStatDate() != null) {
                byDate.put(row.getStatDate(), row);
            }
        }

        List<StatsTrendPointVO> points = new ArrayList<>(
                (int) Math.min(ChronoUnit.DAYS.between(range.fromDate(), range.toDate()) + 1, MAX_RANGE_DAYS));
        for (LocalDate day = range.fromDate(); !day.isAfter(range.toDate()); day = day.plusDays(1)) {
            RetrievalTrendRow row = byDate.get(day);
            if (row == null) {
                points.add(new StatsTrendPointVO(formatDate(day), 0L, 0.0, 0.0));
                continue;
            }
            long requestCount = nullSafe(row.getRequestCount());
            points.add(new StatsTrendPointVO(
                    formatDate(day),
                    requestCount,
                    rate(nullSafe(row.getHitCount()), requestCount),
                    rate(nullSafe(row.getRejectCount()), requestCount)));
        }
        return List.copyOf(points);
    }

    /** 把"没有数据"的窗口也补成一份全 0 的序列，让响应形状在任何情况下都一样 */
    private static List<StatsTrendPointVO> zeroTrend(Range range) {
        List<StatsTrendPointVO> points = new ArrayList<>();
        for (LocalDate day = range.fromDate(); !day.isAfter(range.toDate()); day = day.plusDays(1)) {
            points.add(new StatsTrendPointVO(formatDate(day), 0L, 0.0, 0.0));
        }
        return List.copyOf(points);
    }

    /**
     * Top 20 高频问题。
     *
     * <p>{@code hit} 的语义（"有没有命中过"而不是"命中率"）与代价写在
     * {@link StatsTopQueryVO} 的类注释里，不要在别处再造一种定义。
     */
    private List<StatsTopQueryVO> topQueries(List<Long> scope, Range range) {
        List<RetrievalTopQueryRow> rows = kbStatsMapper.selectTopQueries(
                scope, range.start(), range.endExclusive(), TOP_QUERY_LIMIT);
        List<StatsTopQueryVO> result = new ArrayList<>(rows.size());
        for (RetrievalTopQueryRow row : rows) {
            result.add(new StatsTopQueryVO(
                    row.getQuestion(),
                    nullSafe(row.getAskCount()),
                    nullSafe(row.getHitCount()) > 0));
        }
        return List.copyOf(result);
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /**
     * 比率，四舍五入到 {@value #RATE_SCALE} 位小数。
     *
     * <p><b>分母 ≤ 0 时返回 0，不返回 NaN / null</b>：{@code 0/0} 在 double 里是 NaN，
     * 而 NaN 序列化出去是 {@code "NaN"} 这种非法 JSON —— 前端一解析整个看板就白屏。
     * "没有文档 / 没有检索"本来就应该展示成 0。
     *
     * <p>用 {@code BigDecimal} 而不是直接除法：{@code (double) 1 / 3} 是
     * {@code 0.3333333333333333}，序列化出去 16 位小数。
     * 它对前端没意义，却会让真机脚本"拿 SQL 自己算一遍再比"永远对不上
     * （两边的运算顺序不同，末位必然有差）。
     */
    private static double rate(long numerator, long denominator) {
        if (denominator <= 0) {
            return 0.0;
        }
        return BigDecimal.valueOf(numerator)
                .divide(BigDecimal.valueOf(denominator), RATE_SCALE, RoundingMode.HALF_UP)
                .doubleValue();
    }

    /**
     * {@code null} → {@code 0}。
     *
     * <p>存在的唯一理由是 SQL 的零行语义：{@code COUNT(*)} 在零行上是 0，
     * 但 {@code SUM(...)} 在零行上是 {@code NULL}。这两者在同一个 {@code SELECT} 里并存，
     * 用 {@code Long} 收下来之后必须逐个兜底 —— 少兜一个就是 NPE。
     */
    private static long nullSafe(Long value) {
        return value == null ? 0L : value;
    }

    private static String formatDate(LocalDate day) {
        return day.format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 解析出来的时间窗口。
     *
     * <p>{@code fromDate} / {@code toDate} 是给"给人看"和"补零循环"用的（日粒度），
     * {@code start} / {@code endExclusive} 是真正绑定到 SQL 的两个参数。
     * 放在一起是为了让"哪两个值必须同源"这件事在类型上就成立 ——
     * 分开传四个参数时，很容易出现 endExclusive 是从另一个变量推出来的。
     *
     * @param fromDate     起始日期（含）
     * @param toDate       结束日期（<b>含</b>，即前端语义上的"到这天"）
     * @param start        起始时刻 = {@code fromDate} 的 0 点
     * @param endExclusive 上界 = {@code toDate + 1 天} 的 0 点，SQL 里用 {@code <}
     */
    private record Range(LocalDate fromDate,
                         LocalDate toDate,
                         LocalDateTime start,
                         LocalDateTime endExclusive) {
    }
}
