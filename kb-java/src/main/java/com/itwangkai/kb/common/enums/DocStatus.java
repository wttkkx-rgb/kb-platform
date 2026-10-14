package com.itwangkai.kb.common.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Locale;

/**
 * 文档解析状态机。
 *
 * <p>流转路径：{@code PENDING -> PARSING -> EMBEDDING -> READY}，
 * 任何一步失败进入 {@code FAILED}（可重试回到 PENDING）。
 *
 * <p>上传是异步长流程，接口立刻返回 {@code PENDING}，前端靠轮询
 * {@code GET /api/doc/{id}/status} 拿状态。所以这个枚举同时携带一个粗粒度进度，
 * 免得前端再维护一份"状态到百分比"的映射。
 *
 * <p><b>状态流转必须收敛到一处</b>：所有改变状态的代码都走 DocStatusMachine，
 * 不要在业务代码里直接 update status，否则状态会四处乱跳、无法追溯。
 */
@Getter
@RequiredArgsConstructor
public enum DocStatus {

    /** 已落对象存储、元数据已入库，解析任务已投递 */
    PENDING("待解析", 0),
    /** Python 侧正在解析文档结构 */
    PARSING("解析中", 30),
    /** 正在切片并写入向量库 */
    EMBEDDING("向量化中", 70),
    /** 就绪，可被检索 */
    READY("就绪", 100),
    /** 失败，可重试 */
    FAILED("失败", 100);

    private final String label;
    private final int progress;

    /** 是否终态 —— 前端据此判断要不要停止轮询 */
    public boolean isTerminal() {
        return this == READY || this == FAILED;
    }

    /** 是否可以被检索到 —— 只有 READY 才有向量可召回 */
    public boolean searchable() {
        return this == READY;
    }

    /**
     * 由字符串找状态，<b>找不到返回 {@code null}</b>（调用方自己决定怎么办）。
     *
     * <p>为什么不抛异常：调用方分两种，处置方式完全不同 ——
     * {@code #36} 回调里遇到认不出的状态应当<b>直接退回 10001</b>（Python 传了契约外的值），
     * 而 {@code kb_doc.status} 从库里读出来时若是个历史脏值，服务层只想<b>忽略</b>它、
     * 别让整个查询崩掉。抛异常会把这两种情况强行统一，反而要调用方到处 try-catch。
     *
     * <p>为什么容忍大小写与首尾空白：跨语言传 JSON 时 {@code "ready"} 和
     * {@code " READY "} 都是常见的笔误，而它们与正确值的差别没有语义 ——
     * 只放行完全相等的字符串，最后表现成"状态永远不动"，排查成本远高于这点宽容。
     * 但<b>不改写</b>成非枚举值就放行：那会让状态机失去判据。
     */
    public static DocStatus find(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return null;
        }
        for (DocStatus status : values()) {
            if (status.name().equals(normalized)) {
                return status;
            }
        }
        return null;
    }
}
