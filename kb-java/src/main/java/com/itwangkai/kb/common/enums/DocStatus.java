package com.itwangkai.kb.common.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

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
}
