package com.itwangkai.kb.modules.doc.dto;

/**
 * 解析/向量化状态（文档 §3.5.7）。<b>前端每 2 秒轮询一次这个接口。</b>
 *
 * <p>{@code progress} 是<b>粗粒度</b>进度，直接取自 {@code DocStatus} 枚举自带的
 * 那个数字（{@code PENDING=0 / PARSING=30 / EMBEDDING=70 / READY=100}），不是按字节数
 * 或切片数算出来的真实百分比 —— 真实的进度只有 Python 侧知道。
 * 把这个映射放在枚举里（而不是前端再维护一份"状态 → 百分比"的表）是为了让它只有一处：
 * 枚举改了，前后端一起改；前端自己抄一份，就会出现"进度条走到 70% 但状态已经 READY"。
 *
 * <p>{@code finished} 就是"要不要停止轮询"。前端不该拿 {@code status == "READY" || == "FAILED"}
 * 去判 —— 那是把状态机的终态知识又抄了一遍，将来加一个终态（比如 {@code CANCELLED}）
 * 两处就会不一致，表现是页面永远在转圈。
 *
 * @param docId        文档 ID（String，理由见 {@code DocVO}）
 * @param status       当前状态名
 * @param progress     0~100 的粗粒度进度
 * @param chunkCount   已完成切片数；未完成时为 0
 * @param errorMessage 失败原因；非 {@code FAILED} 时为 {@code null}
 * @param finished     是否终态 —— 前端据此停止轮询
 */
public record DocStatusVO(String docId,
                          String status,
                          int progress,
                          int chunkCount,
                          String errorMessage,
                          boolean finished) {
}
