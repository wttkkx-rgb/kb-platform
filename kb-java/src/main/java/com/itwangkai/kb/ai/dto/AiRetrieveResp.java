package com.itwangkai.kb.ai.dto;

import lombok.Data;

import java.util.List;

/**
 * {@code POST /ai/retrieve} 的响应体（文档 §4.2）。
 */
@Data
public class AiRetrieveResp {

    /** 召回片段。没召回到就是空列表，不是 {@code null}、也不是错误。 */
    private List<AiSegment> segments;

    /**
     * Python 侧耗时（毫秒）。
     *
     * <p>故意保留：出问题时第一个要回答的是「检索慢还是生成慢」，
     * 少了这个数就只能靠猜。Java 侧自己的耗时另外记，两者相减即得网络与序列化开销。
     */
    private Long costMs;
}
