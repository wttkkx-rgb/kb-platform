package com.itwangkai.kb.modules.chat.service.impl;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.dto.AiRetrieveReq;
import com.itwangkai.kb.ai.dto.AiRetrieveResp;
import com.itwangkai.kb.ai.dto.AiSegment;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.chat.dto.FilterSummaryVO;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugReq;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugVO;
import com.itwangkai.kb.modules.chat.dto.RetrievedSegmentVO;
import com.itwangkai.kb.modules.chat.service.ChatProxyService;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 检索调试实现（文档 §3.6.6 + §4.2）。
 *
 * <p>本类只做一件事、但必须做对：<b>把"谁能看什么"翻译成两个集合，交给 Python 去过滤</b>。
 * 三个要点：
 *
 * <p><b>1. 权限过滤是在"下发条件"里完成的，不在结果里筛。</b> §4.2 是硬性要求
 * （原文：「不能先全量检索再在 Java 侧过滤——那已经泄漏了」）。所以这里绝不出现
 * "拿到 segments 之后再按 kbId 过滤掉几条"的写法 —— 那种代码看起来得到一样的结果，
 * 但那些片段已经被取出来过了，日志、缓存、模型上下文里都可能留下痕迹。
 *
 * <p><b>2. 空集合必须短路，不能传空下去。</b> 两个集合都可能是空的：
 * 用户没有任何可见的库（比如新员工、所有授权都被撤了）。这时<b>不能</b>调 Python：
 * {@code kbIds} 传空数组，Python 有两种合理解读——"不过滤"（等于全库检索）或
 * "没有可查的库"（返回空）——而我们无法保证它选后者。所以这里在 Java 侧就返回空结果。
 * 同一件事在 {@code deptIds} 上更明显：{@code AiClient} 的注释写着它必须非空。
 * 这是**失败方向朝收紧**：宁可答不出来，不能答出不该看的。
 *
 * <p><b>3. 越权 {@code kbId} 是"忽略"而不是"报错"。</b> §3.6.6 的对抗测试用法就是
 * 「用无权限账号调同一问题，{@code segments} 必须为空」—— 也就是说这种情况要返回
 * HTTP 200 + 空列表，不是 403。若改成报错，验收脚本就得靠异常来判定，
 * 而"哪些库被我忽略了"这件事在 {@code filterSummary} 里已经能看见，不需要用错误码表达。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatProxyServiceImpl implements ChatProxyService {

    /**
     * {@code retrievalMode} 的白名单，取值来自 §3.6.6 的字段表（{@code vector} / {@code hybrid}）。
     *
     * <p><b>这里不接受 §3.6.5 的 {@code auto}</b>：那个值属于问答接口，语义是"让服务端挑"，
     * 而调试接口存在的意义正是"把挑的过程摊开"——接受 auto 就等于允许一个"我也不知道用哪种"
     * 的调试请求，与这个接口的用途相矛盾。文档没写 auto，就不擅自加。
     */
    private static final Set<String> RETRIEVAL_MODES = Set.of("vector", "hybrid");

    private static final String RETRIEVAL_MODE_DEFAULT = "hybrid";

    /** §3.6.6 的默认召回条数（与 §3.6.5 问答的 5 不同，见 {@code RetrieveDebugReq} 的注释） */
    private static final int TOP_K_DEFAULT = 10;

    private final AiClient aiClient;
    private final KbPermissionService permissionService;

    @Override
    public RetrieveDebugVO retrieve(RetrieveDebugReq req) {
        LoginUser current = UserContext.require();

        List<String> deptIds = toStrings(permissionService.accessibleDeptIds(current));
        List<String> kbIds = effectiveKbIds(current, req.getKbIds());
        FilterSummaryVO filterSummary = new FilterSummaryVO(deptIds, kbIds);

        if (deptIds.isEmpty() || kbIds.isEmpty()) {
            // 见类注释第 2 条。distinguish 两种情况只为日志好读，行为一样。
            log.warn("检索调试短路：可见范围为空，不调 Python。userId={} deptId={} deptIds={} kbIds={}",
                    current.id(), current.deptId(), deptIds, kbIds);
            return new RetrieveDebugVO(List.of(), 0L, filterSummary);
        }

        AiRetrieveReq aiRequest = new AiRetrieveReq();
        aiRequest.setQuestion(req.getQuestion().trim());
        aiRequest.setDeptIds(deptIds);
        aiRequest.setKbIds(kbIds);
        aiRequest.setTopK(req.getTopK() == null ? TOP_K_DEFAULT : req.getTopK());
        aiRequest.setRetrievalMode(normalizeMode(req.getRetrievalMode()));
        aiRequest.setEnableRerank(req.getEnableRerank() != null && req.getEnableRerank());

        AiRetrieveResp response = aiClient.retrieve(aiRequest);
        long costMs = response != null && response.getCostMs() != null ? response.getCostMs() : 0L;
        List<RetrievedSegmentVO> segments = toSegments(
                response == null ? null : response.getSegments(),
                Boolean.TRUE.equals(req.getWithVectorScore()),
                Boolean.TRUE.equals(req.getWithBm25Score()));

        log.debug("检索调试 userId={} 命中 {} 段 costMs={} 过滤条件={}",
                current.id(), segments.size(), costMs, filterSummary);
        return new RetrieveDebugVO(segments, costMs, filterSummary);
    }

    /**
     * 算出真正下发的知识库集合。
     *
     * <p>不传 {@code kbIds} → 用当前用户<b>全部可见的库</b>（§3.6.6 的字段说明是"限定知识库"，
     * 不传就是"不限"，而不限的边界永远是可见集合，不能是"全部库"）。
     *
     * <p>传了 → 与可见集合求交集，<b>保持调用方给的顺序</b>（用 {@code LinkedHashSet} 去重）。
     * 顺序其实不影响结果，但保持它能让"我传了 3 个、回显里还是那 3 个的次序"这件事可核对。
     */
    private List<String> effectiveKbIds(LoginUser current, List<String> requested) {
        List<Long> visible = permissionService.accessibleKbIds(current);
        if (requested == null || requested.isEmpty()) {
            return toStrings(visible);
        }
        Set<Long> visibleSet = new LinkedHashSet<>(visible);
        Set<String> intersected = new LinkedHashSet<>(requested.size());
        for (String item : requested) {
            // 先解析成雪花号再比：直接比字符串的话，"09002" 与 "9002" 会被判成两个不同的库，
            // 于是"我明明有这个库的权限"却查不到东西。
            Long kbId = IdUtils.parseLong(item, "知识库 ID");
            if (visibleSet.contains(kbId)) {
                intersected.add(String.valueOf(kbId));
            }
        }
        return List.copyOf(intersected);
    }

    /**
     * {@code retrievalMode} 归一化。空 → 默认 {@code hybrid}；认不出的值 → {@code 10001}。
     *
     * <p>与 {@code DocServiceImpl#normalizeSortBy} 同一个写法：白名单在 Java 侧，
     * 不在注解里 —— 注解只知道"字符串合法"，拦不住"合法但 Python 那边没有这个分支"。
     */
    private String normalizeMode(String raw) {
        if (!StringUtils.hasText(raw)) {
            return RETRIEVAL_MODE_DEFAULT;
        }
        String value = raw.trim().toLowerCase();
        if (!RETRIEVAL_MODES.contains(value)) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "retrievalMode 只能是 vector 或 hybrid");
        }
        return value;
    }

    /**
     * {@code AiSegment} → 出参，顺带做"分项分的响应投影"。
     *
     * <p>§4.2 的响应里<b>总是</b>带 {@code vectorScore} / {@code bm25Score}，
     * 而 §3.6.6 把它们做成了可选（{@code withVectorScore} / {@code withBm25Score}）。
     * 所以这里不是"向 Python 少要"，而是"拿到之后按调用方要求丢掉"——
     * 好处是 §4.2 的跨服务契约一个字段都不用动（见 {@code RetrieveDebugReq} 的注释）。
     */
    private List<RetrievedSegmentVO> toSegments(List<AiSegment> segments,
                                                boolean withVectorScore,
                                                boolean withBm25Score) {
        if (segments == null || segments.isEmpty()) {
            return List.of();
        }
        List<RetrievedSegmentVO> result = new ArrayList<>(segments.size());
        for (AiSegment segment : segments) {
            if (segment == null) {
                continue;
            }
            result.add(new RetrievedSegmentVO(
                    segment.getSegmentId(),
                    segment.getDocId(),
                    segment.getDocTitle(),
                    segment.getHeadingPath(),
                    segment.getPageNo(),
                    segment.getContent(),
                    segment.getScore(),
                    withVectorScore ? segment.getVectorScore() : null,
                    withBm25Score ? segment.getBm25Score() : null,
                    segment.getRerankScore()));
        }
        return result;
    }

    private static List<String> toStrings(List<Long> ids) {
        return ids.stream().map(String::valueOf).toList();
    }
}
