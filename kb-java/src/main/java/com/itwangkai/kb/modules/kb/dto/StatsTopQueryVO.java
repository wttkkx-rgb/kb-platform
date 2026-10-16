package com.itwangkai.kb.modules.kb.dto;

/**
 * {@code /api/kb/stats} 响应里 {@code topQueries[]} 的一项（文档 §3.3.6）。
 *
 * <p><b>{@code hit} 的语义是"这个问题<b>有没有命中过</b>"，不是"命中率"。</b>
 * 定的判据是 {@code 命中次数 > 0}。文档给的例子是 {@code {"question":"年假怎么算","count":9,"hit":true}}，
 * 一个布尔值，所以只能在"命中过/从没命中"里挑一个问法。挑后者的理由：
 * 这个列表的用途是<b>找 bad case</b>（§3.7.2 建这张表就是"每周看一次 bad case"），
 * 而 {@code hit = false} 恰好筛出的就是"被反复问、却一次都没答上来"的问题 ——
 * 那是要立刻补文档或改切片的。反过来，若把它定义成"命中率 ≥ 某阈值"，
 * 就得先拍一个阈值，而阈值一改这个字段的语义就变了，前端没法解释。
 *
 * <p><b>代价（写在明处）</b>：{@code 问 9 次命中 1 次}和{@code 问 9 次命中 9 次}都是
 * {@code hit = true}，看不出差别。要区分就得把命中次数也下发，那是改契约，
 * 等前端真的提出来再说 —— 现在这个列表是给人扫一眼找问题的，不是做报表的。
 *
 * <p><b>排序</b>：{@code count} 降序，同频次按问题文本升序。第二个排序键不是可有可无的 ——
 * 没有它时同频次的项顺序由数据库决定（MySQL 不保证稳定），翻页/刷新会看到列表在跳。
 *
 * @param question 问题原文（入库前已 trim + 截断到 2000 字符，<b>未做其它归一化</b>）
 * @param count    被问次数
 * @param hit      是否至少命中过一次
 */
public record StatsTopQueryVO(String question,
                              long count,
                              boolean hit) {
}
