package com.itwangkai.kb.modules.kb.service;

import com.itwangkai.kb.modules.kb.dto.KbStatsQuery;
import com.itwangkai.kb.modules.kb.dto.KbStatsVO;

/**
 * 统计看板（文档 §3.3.6）。
 *
 * <p>只有一个方法，但它的<b>授权口径</b>值得单独说清楚，因为这是全项目里
 * 第二个"按范围"而不是"按单个资源"判权限的接口（第一个是 {@code GET /api/kb} 列表）：
 * <ul>
 *   <li>不传 {@code kbId} → 统计<b>当前用户可见的全部知识库</b>，范围来自
 *       {@code KbPermissionService#accessibleKbIds}。这是唯一入口，本模块不自己拼
 *       {@code INTERNAL ∪ owner ∪ grant} 的 SQL —— 抄第二份规则的结果是
 *       "列表里有的库，统计里查不到"，而两边都看起来对。</li>
 *   <li>传了 {@code kbId} → 该库必须有 READ，否则 {@code 10003}。</li>
 *   <li>可见范围为空 → 直接返回全 0，<b>不查库</b>。既是因为
 *       {@code kb_id IN ()} 是语法错误，也是因为"没有可见库"必须收敛成
 *       "什么都看不到"，不能变成"不过滤"（fail-closed）。</li>
 * </ul>
 */
public interface KbStatsService {

    /**
     * 取统计看板数据。
     *
     * @param query 查询参数；{@code null} 视同"三个参数都没传"（统计全部可见库 + 近 7 天）。
     *              Spring 绑定 GET 查询串时不会给 {@code null}，留着是为了单测能直接调。
     * @return 见 {@link KbStatsVO}。任何维度没有数据都返回 0 / 空数组，不返回 {@code null}
     */
    KbStatsVO stats(KbStatsQuery query);
}
