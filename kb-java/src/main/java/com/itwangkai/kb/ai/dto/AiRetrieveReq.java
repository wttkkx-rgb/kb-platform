package com.itwangkai.kb.ai.dto;

import lombok.Data;

import java.util.List;

/**
 * {@code POST /ai/retrieve} 的请求体（文档 §4.2）。只检索不生成。
 */
@Data
public class AiRetrieveReq {

    private String question;

    /**
     * <b>必填</b>，而且不能填空集合。
     *
     * <p>文档 §4.2 的硬性要求：权限过滤必须落在<b>向量检索层</b> ——
     * Java 把当前用户可见的部门集合交给 Python，由 Python 把它变成检索条件的过滤表达式。
     * 「先全量检索、再在 Java 侧过滤」被明确禁止（返回结果本身就带着不该看的切片内容，
     * 那已经算泄漏了，过滤只是事后补救）。
     */
    private List<String> deptIds;

    /** 限定检索的知识库。调用方必须先与"用户可见的库"求交集，越权部分不能传下去。 */
    private List<String> kbIds;

    /** 召回条数。文档 §3.6.5 给问答的默认是 5、范围 1~20。 */
    private Integer topK;

    /** {@code auto} / {@code vector} / {@code hybrid}（BM25 + 向量 + RRF）。 */
    private String retrievalMode;

    /** 是否启用精排（粗排 50 → 精排 5）。 */
    private Boolean enableRerank;
}
