package com.itwangkai.kb.ai.dto;

import lombok.Data;

import java.util.List;

/**
 * {@code POST /ai/ingest} 的请求体（文档 §4.1）。
 *
 * <p><b>字段名必须与文档逐字一致</b>：这是跨语言契约。改一个字母，Python 侧不会报错，
 * 它只是安静地少做一件事 —— 比如没拿到 {@code deptId}，切片元数据里就没有权限字段，
 * 检索时的部门过滤形同虚设，而这一步不会产生任何一条错误日志。这是最难查的一类问题，
 * 所以这里的注释只做一件事：说明每个字段"少了会怎样"。
 *
 * <p>ID 一律用 {@code String}：文档 §1.6 规定雪花号在 JSON 里序列化成字符串
 * （19 位 Long 超出 JS 安全整数范围）。跟着用 String，就不必在序列化器上开特例。
 */
@Data
public class AiIngestReq {

    /** 文档 ID（{@code kb_doc.id} 的字符串形式） */
    private String docId;

    /** 知识库 ID */
    private String kbId;

    /**
     * 文件地址。文档 §4.1 明确要求是<b>预签名地址、带短期有效期</b> ——
     * 所以这个请求体不能缓存后重发，每次投递都要重新生成 URL。
     */
    private String fileUrl;

    /** {@code pdf} / {@code docx} / {@code md} / {@code txt} */
    private String fileType;

    private String docTitle;

    /**
     * <b>权限过滤字段</b>，文档 §4.1 用加粗标了它。
     *
     * <p>Python 必须把它写进<b>每个切片</b>的元数据：§4.2 的部门过滤就是把条件下推到
     * 向量检索层（ES filter / Milvus expr 里的 {@code dept_id in [...]}）实现的。
     * 少了它，检索层就没有办法只召回该看的切片 —— 那时唯一的选择是全量召回再在 Java 侧过滤，
     * 而文档 §4.2 明确禁止这条路（那已经算是泄漏了）。
     */
    private String deptId;

    /** 可见部门列表，同样要写进切片元数据。 */
    private List<String> aclDeptIds;

    /** 切片长度（字符数），来自知识库配置。 */
    private Integer chunkSize;

    /** 切片重叠长度。 */
    private Integer chunkOverlap;

    /** 索引版本。重建索引时递增，Python 用它做新旧隔离与旧向量清理。 */
    private Integer indexVersion;

    /** 处理完成后 Python 回调的地址（文档 §3.7.1，固定 {@code /internal/ai/callback/ingest}）。 */
    private String callbackUrl;

    /**
     * 链路追踪。
     *
     * <p>文档 §4.1 把它列为 body 字段，而 §1.2 / §4.4 又要求 {@code X-Trace-Id} 走头 ——
     * 两个都发（{@code AiClient} 里同时写了头和 body），代价是 Python 侧要自己决定取哪个。
     * 待定项 ⑦ 定的就是这件事。
     */
    private String traceId;
}
