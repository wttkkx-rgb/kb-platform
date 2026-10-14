package com.itwangkai.kb.modules.doc.service;

import com.itwangkai.kb.common.enums.DocStatus;

import java.util.Map;

/**
 * 文档解析状态机的<b>唯一流转判据</b>（文档 §5.2 指定放在 {@code modules/doc/service}）。
 *
 * <p>为什么必须收敛到一处：状态会被三方推动 —— Python 的回调（{@code #36}）、
 * 重建索引接口（§3.5.9）、上传初始化（§3.5.1）。任何一处自己写"能不能改"的 if，
 * 都会在别处被绕过，最后表现成"文档状态会莫名倒退"或"卡在 PARSING 不动"，
 * 而这两种现象都极难从日志里还原出是谁写的。
 *
 * <p><b>纯函数、无 Spring、无 IO。</b>判据只依赖两个状态本身，不查库、不看时间。
 * 这样它可以被单独测，也让"到底哪条边合法"这件事在一屏内看完。
 */
public final class DocStatusMachine {

    /**
     * 状态的前进顺序。
     *
     * <p><b>刻意手写这张表，不用 {@code ordinal()}。</b>用 ordinal 的话，
     * 哪天有人往枚举中间插一个新状态（比如加一个 {@code OCR}），
     * 所有比较关系会<b>静默改变语义</b>，而且编译、测试都不会报错。
     * 同一课在 {@code KbPermissionServiceImpl#LEVEL_RANK} 上已经吃过一次
     * （`MAX(perm_level)` 按字母序比大小）。
     *
     * <p>{@code FAILED} 给 4 只是为了让它有一个确定的值；它作为终态的语义
     * 由下面的分支单独处理，不靠这个数字。
     */
    private static final Map<DocStatus, Integer> RANK = Map.of(
            DocStatus.PENDING, 0,
            DocStatus.PARSING, 1,
            DocStatus.EMBEDDING, 2,
            DocStatus.READY, 3,
            DocStatus.FAILED, 4);

    private DocStatusMachine() {
    }

    /**
     * 类加载时先确认上表把枚举登记全了。
     *
     * <p>为什么不靠 {@code rank()} 兜底：{@code Map.of} 不会检查"每个枚举都登记了"，
     * 漏登记的那条边会在<b>运行期</b>才抛异常，而那时它已经变成一个 500 ——
     * 于是"新加了一个状态"这件事以"线上偶发系统繁忙"的形式暴露出来。
     * 在这里直接失败则相反：类初始化失败会炸在启动/第一次使用上，一眼能看出原因。
     */
    static {
        for (DocStatus status : DocStatus.values()) {
            if (!RANK.containsKey(status)) {
                throw new IllegalStateException(
                        "DocStatus 新增了状态 " + status + " 却没登记到 DocStatusMachine.RANK —— "
                                + "状态机认不出它就等于所有涉及它的流转都判错，所以宁可起不来");
            }
        }
    }

    /**
     * 从 {@code from} 能否流转到 {@code to}。
     *
     * <p>规则（每一条都对应一个真实会发生的场景）：
     * <ul>
     *   <li><b>同状态一律 false。</b>那不是"流转"，是重复回调。调用方要先判等、
     *       按幂等处理（返回 {@code accepted: true} 但不写库），别指望这里给出 true。</li>
     *   <li><b>任何非终态 → {@code FAILED}</b>：解析和向量化都可能在任意一步炸掉，
     *       失败原因是必填的。反过来 {@code READY → FAILED} <b>不允许</b> ——
     *       一个已经能被检索的文档不该因为一次迟到的失败上报变成不可用；
     *       真失败了，那也是下一版索引的事（版本变了，走新版本那条路）。</li>
     *   <li><b>同版本内只能向前</b>（{@code PENDING → PARSING → EMBEDDING → READY}）。
     *       回调可能乱序到达，而"前进"是单调的：{@code EMBEDDING} 已经写进去之后，
     *       一条迟到的 {@code PARSING} 不该把进度打回去，否则前端进度条会来回跳。</li>
     *   <li><b>{@code FAILED → PENDING}</b> 允许，这是 {@code DocStatus} 自己声明的重试复位
     *       （"可重试回到 PENDING"）。注意重试实际上会同时把 {@code index_version} +1，
     *       于是判断先走"版本不等即丢弃"那条路，根本轮不到这里 —— 保留这条边是为了
     *       "只复位状态、不换版本"的场合（Step 3 的上传重试）不至于被状态机挡住。</li>
     *   <li><b>回调不能把文档打回 {@code PENDING}</b>：{@code PENDING} 的含义是
     *       "任务还没投出去"，而回调到达本身就说明任务已经在跑了。</li>
     * </ul>
     */
    public static boolean canTransit(DocStatus from, DocStatus to) {
        if (from == null || to == null || from == to) {
            return false;
        }
        if (to == DocStatus.FAILED) {
            return !from.isTerminal();
        }
        if (from == DocStatus.FAILED) {
            return to == DocStatus.PENDING;
        }
        if (to == DocStatus.PENDING) {
            // 到这儿 from 一定不是 FAILED（上面已拦），所以这就是"把文档打回待解析"，不允许
            return false;
        }
        return rank(to) > rank(from);
    }

    /**
     * 前进顺序的数值。
     *
     * <p>表里每个枚举都已经在静态块里核对过，所以这里的 {@code null} 分支理论上到不了。
     * 留着它是为了"以后有人绕过静态块改这张表"时不至于拿到一个静默的错误答案 ——
     * 抛异常总好过把未知状态当成 0（最前面）。
     */
    private static int rank(DocStatus status) {
        Integer value = RANK.get(status);
        if (value == null) {
            throw new IllegalStateException("DocStatus 未登记前进顺序：" + status);
        }
        return value;
    }

    /** 供测试与排查用：拿到前进顺序表（只读）。 */
    public static Map<DocStatus, Integer> ranks() {
        return RANK;
    }
}
