package com.itwangkai.kb.ai.dto;

import lombok.Data;

/**
 * {@code POST /ai/purge} 的响应体（文档 §4.6）。
 *
 * <p>两个计数<b>只用于打日志</b>，不参与任何判定：调用点在事务已提交之后，
 * 这时候"清掉了几个"只影响日志读起来有没有线索，不影响用户的请求结果。
 *
 * <p><b>为什么不返回被删的 segmentId 列表</b>：删整库时可能几千个，
 * 而 Java 侧没有任何地方要用它们 —— 响应体越大，两边理解不一致的机会越多。
 */
@Data
public class AiPurgeResp {

    /** 实际删掉的切片行数（幂等：重复调用时第二次是 0）。 */
    private Integer deletedChunks;

    /**
     * 实际匹配到的文档数。<b>不等于请求里 {@code docIds} 的个数</b>：
     * 对不上时才是需要人看的时候（比如删了 3 篇、这里只匹配到 2 篇，
     * 说明有一篇从没成功 ingest 过、压根没有切片），那正是排查的入口。
     */
    private Integer matchedDocs;
}
