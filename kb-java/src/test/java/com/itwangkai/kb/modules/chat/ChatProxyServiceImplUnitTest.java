package com.itwangkai.kb.modules.chat;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.dto.AiRetrieveReq;
import com.itwangkai.kb.ai.dto.AiRetrieveResp;
import com.itwangkai.kb.ai.dto.AiSegment;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugReq;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugVO;
import com.itwangkai.kb.modules.chat.service.impl.ChatProxyServiceImpl;
import com.itwangkai.kb.modules.chat.support.VisibleScopeResolver;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code ChatProxyServiceImpl} 里<b>HTTP 测试打不到的那几条分支</b>。
 *
 * <p>为什么单独开一个不起容器的类：{@code ChatApiWebTest} 已经用真桩覆盖了
 * "下发什么、拿到什么怎么投影"；但有两类分支它在种子数据上<b>构造不出来</b>：
 * <ul>
 *   <li><b>可见范围为空</b>：种子用户都有部门、都有可见的库，所以走不到短路那条路。
 *       而那条路正是 fail-closed 的落点 —— 它要是坏了，表现是"该返回空的请求
 *       带着空 {@code kbIds} 发给了 Python"，而对面可能理解成"不过滤"。
 *       这一条只能靠把 {@code KbPermissionService} 换成桩来验。</li>
 *   <li><b>参数归一化的边角</b>：{@code retrievalMode} 传大写、{@code topK} 不传、
 *       {@code AiRetrieveResp.costMs} 为 null。走 HTTP 要为此各写一个用例，
 *       而它们其实是在断"Java 侧怎么拼请求"这一件事。</li>
 * </ul>
 *
 * <p>它<b>不替代</b> {@code ChatApiWebTest}：这里连 SQL 都没跑，断的只是 Java 侧的分支选择。
 * 两边加起来才是"这条规则真的成立"。
 *
 * <p>用 {@code UserContext.set()} 而不是 {@code SecurityContextHolder} 造登录态 ——
 * Service 只认前者，为它拉一个安全上下文是给自己找麻烦（与 {@code DocServiceImplUnitTest} 同款）。
 */
@DisplayName("ChatProxyServiceImpl：短路（fail-closed）、请求拼装与分数投影")
class ChatProxyServiceImplUnitTest {

    private static final long KB_VISIBLE = 9002L;
    private static final long KB_FORBIDDEN = 9003L;

    private AiClient aiClient;
    private KbPermissionService permissionService;
    private ChatProxyServiceImpl service;

    @BeforeEach
    void setUp() {
        aiClient = mock(AiClient.class);
        permissionService = mock(KbPermissionService.class);
        // 可见范围的算法现在收在 VisibleScopeResolver 里（§3.6.6 与 §3.6.5 共用一份）。
        // 这里仍然只桩掉 KbPermissionService —— 断的还是"Java 侧怎么拼请求、什么时候短路"。
        service = new ChatProxyServiceImpl(aiClient, new VisibleScopeResolver(permissionService));
        UserContext.set(new LoginUser(2L, "zhangsan", "张三", 1001L, List.of("USER")));
    }

    @AfterEach
    void tearDown() {
        // 线程级上下文，不清理会跟着这个线程走到下一个测试类
        UserContext.clear();
    }

    // ==================================================================
    // 短路：可见范围为空 → 不调 Python
    // ==================================================================

    @Test
    @DisplayName("★ 可见部门为空 → 短路，一个请求都不发（fail-closed）")
    void emptyDeptScopeShortCircuits() {
        when(permissionService.accessibleDeptIds(any())).thenReturn(List.of());
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_VISIBLE));

        RetrieveDebugVO result = service.retrieve(request("年假怎么算"));

        assertThat(result.segments()).isEmpty();
        assertThat(result.costMs()).isZero();
        assertThat(result.filterSummary().deptIds()).isEmpty();
        assertThat(result.filterSummary().kbIds()).containsExactly("9002");
        verify(aiClient, never()).retrieve(any());
    }

    @Test
    @DisplayName("★ 可见库为空 → 短路；绝不能带着空 kbIds 去问 Python")
    void emptyKbScopeShortCircuits() {
        when(permissionService.accessibleDeptIds(any())).thenReturn(List.of(1001L, 1000L));
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of());

        RetrieveDebugVO result = service.retrieve(request("年假怎么算"));

        assertThat(result.segments()).isEmpty();
        assertThat(result.filterSummary().kbIds()).isEmpty();
        verify(aiClient, never()).retrieve(any());
    }

    @Test
    @DisplayName("传了 kbIds 但全部越权 → 交集为空，同样短路（不是 403）")
    void fullyForbiddenKbScopeShortCircuits() {
        when(permissionService.accessibleDeptIds(any())).thenReturn(List.of(1001L, 1000L));
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(KB_VISIBLE));

        RetrieveDebugReq req = request("人事制度");
        req.setKbIds(List.of(String.valueOf(KB_FORBIDDEN)));
        RetrieveDebugVO result = service.retrieve(req);

        assertThat(result.segments()).isEmpty();
        verify(aiClient, never()).retrieve(any());
    }

    // ==================================================================
    // 请求拼装
    // ==================================================================

    @Test
    @DisplayName("默认值：topK=10、retrievalMode=auto、enableRerank=false；question 先 trim")
    void requestCarriesDefaults() {
        givenFullScope();
        when(aiClient.retrieve(any())).thenReturn(emptyResponse());

        service.retrieve(request("  年假怎么算  "));

        AiRetrieveReq sent = captureRequest();
        assertThat(sent.getQuestion()).isEqualTo("年假怎么算");
        assertThat(sent.getTopK()).isEqualTo(10);
        assertThat(sent.getRetrievalMode()).isEqualTo("auto");
        assertThat(sent.getEnableRerank()).isFalse();
        assertThat(sent.getDeptIds()).as("自身部门在前，祖先在后").containsExactly("1001", "1000");
        assertThat(sent.getKbIds()).containsExactly("9001", "9002", "9004");
    }

    @Test
    @DisplayName("retrievalMode=auto 原样下发（不在 Java 侧解释成具体模式）")
    void autoModeIsPassedThroughVerbatim() {
        givenFullScope();
        when(aiClient.retrieve(any())).thenReturn(emptyResponse());

        RetrieveDebugReq req = request("年假");
        req.setRetrievalMode("AUTO");
        service.retrieve(req);

        assertThat(captureRequest().getRetrievalMode())
                .as("大小写归一化到小写，但值本身不被替换")
                .isEqualTo("auto");
    }

    @Test
    @DisplayName("retrievalMode 大小写不敏感（VECTOR → vector）")
    void retrievalModeIsNormalized() {
        givenFullScope();
        when(aiClient.retrieve(any())).thenReturn(emptyResponse());

        RetrieveDebugReq req = request("年假");
        req.setRetrievalMode(" VECTOR ");
        service.retrieve(req);

        assertThat(captureRequest().getRetrievalMode()).isEqualTo("vector");
    }

    @Test
    @DisplayName("认不出的 retrievalMode → 10001（不静默降级成 hybrid）")
    void unknownRetrievalModeIsRejected() {
        givenFullScope();

        RetrieveDebugReq req = request("年假");
        req.setRetrievalMode("bm25-only");

        assertThatThrownBy(() -> service.retrieve(req))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getResultCode())
                .isEqualTo(ResultCode.PARAM_INVALID);
        verify(aiClient, never()).retrieve(any());
    }

    @Test
    @DisplayName("只传可见库的子集 → 交集保留调用方的顺序，越权的丢掉")
    void kbIdsAreIntersectedWithVisibleSet() {
        givenFullScope();
        when(aiClient.retrieve(any())).thenReturn(emptyResponse());

        RetrieveDebugReq req = request("年假");
        req.setKbIds(List.of("9004", "9003", "9002"));
        RetrieveDebugVO result = service.retrieve(req);

        assertThat(captureRequest().getKbIds()).containsExactly("9004", "9002");
        assertThat(result.filterSummary().kbIds()).containsExactly("9004", "9002");
    }

    @Test
    @DisplayName("未传 kbIds → 用当前用户全部可见的库")
    void missingKbIdsFallsBackToAllVisible() {
        givenFullScope();
        when(aiClient.retrieve(any())).thenReturn(emptyResponse());

        RetrieveDebugReq req = request("年假");
        req.setKbIds(null);
        service.retrieve(req);

        assertThat(captureRequest().getKbIds()).containsExactly("9001", "9002", "9004");
    }

    // ==================================================================
    // 响应投影
    // ==================================================================

    @Test
    @DisplayName("★ 分项分按开关投影：没要的置 null，要的原样透传")
    void scoreProjectionHonoursFlags() {
        givenFullScope();
        when(aiClient.retrieve(any())).thenReturn(responseWithScores());

        RetrieveDebugVO byDefault = service.retrieve(request("年假"));
        assertThat(byDefault.segments()).hasSize(1);
        assertThat(byDefault.segments().get(0).vectorScore()).isNull();
        assertThat(byDefault.segments().get(0).bm25Score()).isNull();
        assertThat(byDefault.segments().get(0).score()).isEqualTo(0.83);
        assertThat(byDefault.segments().get(0).rerankScore()).isEqualTo(0.91);

        RetrieveDebugReq withScores = request("年假");
        withScores.setWithVectorScore(Boolean.TRUE);
        withScores.setWithBm25Score(Boolean.TRUE);
        RetrieveDebugVO projected = service.retrieve(withScores);
        assertThat(projected.segments().get(0).vectorScore()).isEqualTo(0.79);
        assertThat(projected.segments().get(0).bm25Score()).isEqualTo(0.66);
    }

    @Test
    @DisplayName("costMs 为 null → 出参给 0（VO 里那个是基本类型 long，拆箱 null 会 NPE）")
    void nullCostBecomesZero() {
        givenFullScope();
        AiRetrieveResp response = new AiRetrieveResp();
        response.setSegments(null);
        response.setCostMs(null);
        when(aiClient.retrieve(any())).thenReturn(response);

        RetrieveDebugVO result = service.retrieve(request("年假"));

        assertThat(result.costMs()).isZero();
        assertThat(result.segments()).as("segments 为 null 按空列表处理，不是错误").isEmpty();
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /** 一个"什么都能看见"的用户：部门 1001 + 祖先 1000，可见库 9001 / 9002 / 9004 */
    private void givenFullScope() {
        when(permissionService.accessibleDeptIds(any())).thenReturn(List.of(1001L, 1000L));
        when(permissionService.accessibleKbIds(any())).thenReturn(List.of(9001L, 9002L, 9004L));
    }

    private AiRetrieveReq captureRequest() {
        ArgumentCaptor<AiRetrieveReq> captor = ArgumentCaptor.forClass(AiRetrieveReq.class);
        verify(aiClient).retrieve(captor.capture());
        return captor.getValue();
    }

    private static RetrieveDebugReq request(String question) {
        RetrieveDebugReq req = new RetrieveDebugReq();
        req.setQuestion(question);
        return req;
    }

    private static AiRetrieveResp emptyResponse() {
        AiRetrieveResp response = new AiRetrieveResp();
        response.setSegments(List.of());
        response.setCostMs(11L);
        return response;
    }

    private static AiRetrieveResp responseWithScores() {
        AiSegment segment = new AiSegment();
        segment.setSegmentId("9701");
        segment.setDocId("9601");
        segment.setDocTitle("研发规范 v1");
        segment.setHeadingPath("研发规范 > 一、分支策略");
        segment.setPageNo(3);
        segment.setContent("满一年五天");
        segment.setScore(0.83);
        segment.setVectorScore(0.79);
        segment.setBm25Score(0.66);
        segment.setRerankScore(0.91);

        AiRetrieveResp response = new AiRetrieveResp();
        response.setSegments(List.of(segment));
        response.setCostMs(312L);
        return response;
    }
}
