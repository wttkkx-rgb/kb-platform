package com.itwangkai.kb.modules.doc.dto;

/**
 * {@code #36} ingest 回调的响应 {@code data}（文档 §3.7.1：{@code {"accepted": true}}）。
 *
 * <p><b>三个字段的分工，跨服务对接时必须按这个理解：</b>
 * <ul>
 *   <li>{@code accepted} —— 这条回调<b>被受理</b>了（受理即不需要重试）。
 *       {@code true} 就当成功、别重发；{@code false} 说明调用方数据有问题（目前只有
 *       {@code DOC_NOT_FOUND}），重试不会自愈，应当告警排查。</li>
 *   <li>{@code applied} —— 库里<b>真的改了</b>。仅供观察与日志，{@code false} 不代表失败。</li>
 *   <li>{@code reason} —— {@code applied = false}（或 {@code accepted = false}）的原因，
 *       取值见 {@link Reasons}；真正应用成功时一定是 {@code null}。</li>
 * </ul>
 *
 * <p><b>为什么要多出 {@code applied} 和 {@code reason} 这两个文档里没有的字段。</b>
 * 文档只定义了 {@code accepted}，于是"重复回调返回 {@code accepted: true} 但不重复流转"
 * 这句话<b>无法被观测</b> —— {@code accepted: true} 既可能是"改了"也可能是"我故意没改"，
 * 两边看起来一模一样，只能去查库才知道到底发生了什么，而跨服务出问题时最先缺的
 * 恰好就是这种信息。新增响应字段对 Python 侧无兼容风险（忽略未知字段即可），
 * 已在待定项里记为对 §3.7.1 的补充。
 *
 * <p><b>{@code accepted = false} 只有一种情况</b>：{@code docId} 在 Java 这边不存在
 * （文档已被删除，或 Python 拿了错的 ID）。这时<b>不</b>返回 HTTP 4xx ——
 * 走 4xx 会让 Python 的 HTTP 客户端抛异常，那条错误路径上什么都做不了；
 * 而 {@code data.accepted = false} 是文档已经定义好的失败表达方式，
 * 落在 200 里两边都好处理。
 *
 * @param accepted 是否受理（受理即无需重试）
 * @param applied  是否真的写库成功
 * @param reason   {@link Reasons} 之一；正常应用时为 {@code null}
 */
public record IngestCallbackVO(boolean accepted, boolean applied, String reason) {

    /** {@code reason} 的取值。是字符串常量而不是枚举：它要原样出现在 JSON 里给 Python 看 */
    public static final class Reasons {

        /** {@code docId} 在 Java 侧查不到（已删除 / ID 不对）。{@code accepted = false} */
        public static final String DOC_NOT_FOUND = "DOC_NOT_FOUND";

        /** 回调带的 {@code indexVersion} 比当前小 —— 上一版的迟到回调，丢弃 */
        public static final String STALE_VERSION = "STALE_VERSION";

        /**
         * 回调带的 {@code indexVersion} 比当前大 —— Java 没发起过这一版。
         *
         * <p>正常流程下不该出现（版本号由 Java 决定并通过 {@code /ai/ingest} 告诉 Python），
         * 出现就说明某一侧有 bug。丢弃并记 WARN，比"顺手接受"更安全：
         * 接受它会把这个 bug 变成脏数据（文档版本被推到一个从未建过索引的版本上）。
         */
        public static final String UNKNOWN_VERSION = "UNKNOWN_VERSION";

        /** 同一版本、同一状态 —— 重复回调，幂等跳过 */
        public static final String DUPLICATE = "DUPLICATE";

        /** 状态机不允许的流转（如 READY → PARSING、EMBEDDING → PARSING） */
        public static final String ILLEGAL_TRANSITION = "ILLEGAL_TRANSITION";

        /** 条件更新 0 行 —— 并发的另一条回调先改了状态/版本 */
        public static final String CONCURRENT_UPDATE = "CONCURRENT_UPDATE";

        private Reasons() {
        }
    }

    /**
     * 真的改了库（{@code accepted = true, applied = true}）。
     *
     * <p>方法名不叫 {@code applied()} —— 那会与记录组件 {@code applied} 的存取方法同名，
     * 编译不过（返回类型不一致）。
     */
    public static IngestCallbackVO ok() {
        return new IngestCallbackVO(true, true, null);
    }

    /**
     * 受理了但没改库（重复 / 版本不符 / 非法流转 / 并发抢输）。
     *
     * <p>{@code accepted} 仍然是 {@code true}：这些情况<b>重发也没用</b>，
     * Python 重试只会把同一个结果再拿一遍。
     */
    public static IngestCallbackVO ignored(String reason) {
        return new IngestCallbackVO(true, false, reason);
    }

    /** 不受理（调用方数据有问题，重试无意义） */
    public static IngestCallbackVO rejected(String reason) {
        return new IngestCallbackVO(false, false, reason);
    }
}
