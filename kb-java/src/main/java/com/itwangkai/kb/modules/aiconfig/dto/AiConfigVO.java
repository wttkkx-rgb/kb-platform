package com.itwangkai.kb.modules.aiconfig.dto;

/**
 * 「我的 AI 设置」读接口的出参（{@code GET /api/user/ai-config}）。
 *
 * <p><b>这里没有、也永远不会有 API Key 的明文或密文</b>。能出到客户端的只有
 * {@link #apiKeyHint}（如 {@code sk-****3f2a}），它的用途是让用户确认"我填的是哪一把"。
 * 前端保存时**不能**把这个打码值当成 Key 回传 —— 服务层把"空值"定义为"不改"
 * （见 {@code AiConfigSaveReq#apiKey}），所以即使有人误回传了也不会把真实 Key 覆盖成
 * 一串星号。这条约定有测试钉着。
 *
 * <p>用 {@code record}：它是纯出参、没有可变状态，构造即完整，不需要 setter。
 * （项目里 {@code KbStatsVO} 等新代码同样用 record。）
 *
 * @param provider   供应商标识；从未配置过时是 {@code null}
 * @param baseUrl    API 根地址；从未配置过时是 {@code null}
 * @param chatModel  选定的模型；可为 {@code null}（表示用供应商默认）
 * @param hasApiKey  是否已保存过 Key。前端据此决定显示"已配置"还是"未配置"，
 *                   比让前端去判断 hint 是否为空更直白
 * @param apiKeyHint 打码提示，未配置时为 {@code null}
 * @param updatedAt  最后更新时间，**带时区偏移**的 ISO-8601（如 {@code 2026-10-16T18:20:31.412+08:00}，
 *                   由 {@code common/util/TimeFormat#iso} 产出）；从未配置过时为 {@code null}。
 *                   <b>刻意用 String 不用 {@code LocalDateTime}</b>：后者序列化出来不带偏移，
 *                   前端 {@code new Date(...)} 在不同浏览器可能按本地时间、也可能按 UTC 解析，
 *                   同一个值能差 8 小时；而且它的格式还受 Jackson 全局配置影响
 *                   （哪天有人打开 {@code WRITE_DATES_AS_TIMESTAMPS}，它会变成
 *                   {@code [2026,10,16,...]}，前端静默显示错乱）。
 *                   这两条教训在统计看板的 {@code trend[].date} 上已经吃过一次。
 */
public record AiConfigVO(
        String provider,
        String baseUrl,
        String chatModel,
        boolean hasApiKey,
        String apiKeyHint,
        String updatedAt) {

    /** 从未配置过时的空态。让 Service 少写一处 {@code new}，也保证空态的口径只有一份。 */
    public static AiConfigVO empty() {
        return new AiConfigVO(null, null, null, false, null, null);
    }
}
