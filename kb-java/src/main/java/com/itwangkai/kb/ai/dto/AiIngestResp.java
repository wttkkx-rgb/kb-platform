package com.itwangkai.kb.ai.dto;

import lombok.Data;

/**
 * {@code POST /ai/ingest} 的响应体（文档 §4.1）。
 *
 * <p>这是<b>异步受理</b>的应答，不代表处理完成 —— 真正的进度靠 Python 回调
 * {@code /internal/ai/callback/ingest}（文档 §3.7.1）推回来。
 */
@Data
public class AiIngestResp {

    /**
     * 是否受理。
     *
     * <p>{@code false} 是<b>正常响应</b>，不是异常：Python 可能因为文档重复、版本过期等原因拒收。
     * 这种情况不该抛 40002（服务暂不可用），误导排查方向。
     */
    private Boolean accepted;

    /** Python 侧的任务号，只用于日志对账。进度<b>不</b>靠它轮询。 */
    private String taskId;
}
