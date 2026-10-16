package com.itwangkai.kb.modules.kb.dto;

import lombok.Data;

/**
 * {@code kb_doc} 按状态计数的数据库行（{@code KbStatsMapper.xml} 的 resultType）。
 *
 * <p><b>两个计数为什么一次查回来</b>：它们是同一个 {@code WHERE} 下的
 * {@code COUNT(*)} 与 {@code SUM(CASE WHEN status = 'READY' ...)}，
 * 拆成两次查询不仅多一次往返，还有更隐蔽的问题 —— 两次查询之间有人传了新文档的话，
 * {@code readyCount / docCount} 可能算出一个 <b>&gt; 1 的覆盖率</b>。
 * 一条 SQL 里取数，分子分母天然是同一个快照。
 *
 * <p><b>为什么用 {@code SUM(CASE ...)} 而不是 {@code COUNT(status = 'READY')}</b>：
 * MySQL 的 {@code COUNT(expr)} 数的是"expr 不为 NULL 的<b>行数</b>"，
 * 而 {@code status = 'READY'} 在 false 时求值为 0（不是 NULL），会被照样数进去 ——
 * 结果永远是文档总数。这是个会静默给出错误答案的写法，不要改。
 *
 * <p><b>字段为什么可空</b>：没有任何文档时 {@code COUNT(*)} 是 0，
 * 但 {@code SUM(...)} 在<b>零行</b>上的返回是 {@code NULL}（不是 0）。
 * 所以这里的 {@code readyCount} 必须是包装类型，服务层再兜底成 0 ——
 * 声明成 {@code long} 就会是 NPE。
 */
@Data
public class DocStatusCountRow {

    /** 未删除的文档总数 */
    private Long docCount;

    /** 其中 {@code status = READY} 的个数；零行时为 {@code null} */
    private Long readyCount;
}
