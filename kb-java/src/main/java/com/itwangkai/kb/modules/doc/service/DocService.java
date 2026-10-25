package com.itwangkai.kb.modules.doc.service;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.modules.doc.dto.DocChunkVO;
import com.itwangkai.kb.modules.doc.dto.DocDetailVO;
import com.itwangkai.kb.modules.doc.dto.DocDownload;
import com.itwangkai.kb.modules.doc.dto.DocPreviewVO;
import com.itwangkai.kb.modules.doc.dto.DocQuery;
import com.itwangkai.kb.modules.doc.dto.DocSegmentVO;
import com.itwangkai.kb.modules.doc.dto.DocStatusSnapshot;
import com.itwangkai.kb.modules.doc.dto.DocUploadCompleteVO;
import com.itwangkai.kb.modules.doc.dto.DocUploadForm;
import com.itwangkai.kb.modules.doc.dto.DocUploadInitForm;
import com.itwangkai.kb.modules.doc.dto.DocUploadInitVO;
import com.itwangkai.kb.modules.doc.dto.DocUploadVO;
import com.itwangkai.kb.modules.doc.dto.DocVO;
import com.itwangkai.kb.modules.doc.dto.ReindexVO;

import java.io.InputStream;

/**
 * 文档元数据服务。文档 §3.5.5 ~ §3.5.11，外加 §3.5.1~§3.5.4 的上传两条路。
 *
 * <p><b>§3.5 的十一个接口现在都有了</b>（2026-10-20 补齐了最后三个）：
 * <ul>
 *   <li>§3.5.1 小文件直传 → {@link #upload}；</li>
 *   <li>§3.5.2 ~ §3.5.4 分片上传三件套 → {@link #initUpload} / {@link #uploadChunk} /
 *       {@link #completeUpload}；</li>
 *   <li>§3.5.5 ~ §3.5.9 元数据侧（列表 / 详情 / 状态 / 删除 / 重建）；</li>
 *   <li>§3.5.10 下载 → {@link #download}（直接流字节，不是预签名 URL）；</li>
 *   <li>§3.5.11 切片原文 → {@link #segment}（转调 kb-ai 的 {@code /ai/segment}）。</li>
 * </ul>
 * 早先这里写着"另外六个做不了，都卡在对象存储/kb-ai 上"——那段已经是历史：
 * 本地磁盘实现把上传下载跑通了，{@code kb_doc_segment} 删掉之后溯源也换了条路。
 *
 * <p><b>权限分工</b>（§3.5 各接口的"认证"行）：
 * <ul>
 *   <li>读（列表 / 详情 / 状态 / 下载 / 切片原文）→ 所属库 {@code READ} 及以上</li>
 *   <li>写（上传 / 删除 / 重建 / 分片合并）→ 所属库 {@code WRITE} 及以上</li>
 * </ul>
 * 注意"写文档"和"改知识库配置"不是一档：前者要 {@code WRITE}，后者要 {@code MANAGE}。
 */
public interface DocService {

    /** 文档列表（§3.5.5）。只返回当前用户**有权访问的知识库**下的文档 */
    PageResult<DocVO> page(DocQuery query);

    /** 文档详情（§3.5.6）。需所属库 READ 及以上 */
    DocDetailVO detail(Long id);

    /**
     * 解析/向量化状态（§3.5.7）。需所属库 READ 及以上。
     *
     * <p>返回体连同 ETag 一起给：ETag 要用 {@code index_version}，而那是服务层手上的数据。
     */
    DocStatusSnapshot status(Long id);

    /** 删除文档（§3.5.8）。需所属库 WRITE 及以上；非终态时抛 {@code 30003} */
    void delete(Long id);

    /** 重建索引 / 重试（§3.5.9）。需所属库 WRITE 及以上；非终态时抛 {@code 30003} */
    ReindexVO reindex(Long id);

    /**
     * 取单个切片原文（§3.5.11）。需所属库 READ 及以上。
     *
     * <p><b>正文与页码/标题路径都不在 Java 手里</b>，这个方法是一次"校验 + 转发"：
     * 校验 {@code segmentId} 确实属于这份文档、校验当前用户能读这份文档所属的库，
     * 然后把 {@code /ai/segment} 的结果原样搬回来。别再往这里加缓存 ——
     * 切片的生命周期由 kb-ai 管（重建索引/删除都会让它失效），缓存一个"已经过期但仍能打开"
     * 的引用，比查不到更糟。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 文档不存在 {@code 10004}、
     *                                                     无库权限 {@code 10003}、
     *                                                     segmentId 不属于该文档 {@code 10001}、
     *                                                     切片已失效 {@code 10004}
     */
    DocSegmentVO segment(Long id, String segmentId);

    /**
     * 上传一个文件并投递解析（§3.5.1）。需目标库 {@code WRITE} 及以上。
     *
     * <p><b>每一步失败都不留半成品</b>，这是本方法唯一的硬约束：
     * <ul>
     *   <li>后缀 / 大小 / {@code extraMeta} 不合法 → 在写盘<b>之前</b>就拒绝（{@code 30001 / 30002 / 10001}）；</li>
     *   <li>写盘失败 → 由 {@code LocalDiskStorage} 清掉自己的临时文件，什么都不留；</li>
     *   <li>落库失败 → 删掉刚写的文件再抛 {@code 50001}；</li>
     *   <li>投递失败 → <b>删掉文件 + 逻辑删除刚插的那行</b>，抛 {@code 50002}。</li>
     * </ul>
     * 最后一条是刻意的（虽然"标成 FAILED 让用户点重试"看起来更友好）：
     * 投递这一步失败时，一份"记录在、没人处理"的文档会让用户以为"正在解析"，
     * 而 {@code reindex} 在 {@code 2026-10-19} 之前<b>不会重新投递解析任务</b>
     * （现在会了，见 V6 与 {@link #reindex}），所以重试也不一定救得回来 ——
     * 直接删掉重传是唯一一条真的走得通的路。
     *
     * @return {@code status = PENDING}；投递成功才有响应，失败一律抛异常
     */
    DocUploadVO upload(DocUploadForm form);

    /**
     * 初始化分片上传（§3.5.2）。需目标库 {@code WRITE} 及以上。
     *
     * <p>它做的事是<b>把所有校验提前</b>：类型、大小、{@code chunkSize}×{@code chunkTotal}
     * 与 {@code fileSize} 的算术关系、{@code fileMd5} 的形态、{@code extraMeta} 是否合法 JSON。
     * 全部通过才建会话 —— 让用户传完 50MB 才被告知"类型不支持"是纯浪费。
     *
     * <p>不写库、不写对象存储，只碰暂存区。所以没有"会话建好了但文件坏了"这种中间态。
     *
     * @param form 见 {@link DocUploadInitForm}（比契约多三个可选字段，理由在那边）
     * @return {@code uploadId} + 已收到的分片（首次为空）。{@code fastUpload} 恒 false
     */
    DocUploadInitVO initUpload(DocUploadInitForm form);

    /**
     * 上传一个分片（§3.5.3）。**只判会话归属，不判库权限**（`complete` 会重判）。
     *
     * <p>重复上传同一序号 = 覆盖，客户端可以无脑重传。
     *
     * @param uploadId      init 拿到的会话 ID
     * @param partNumber    从 1 开始
     * @param declaredBytes 请求的 {@code Content-Length}；{@code -1} 表示没给（分块传输）。
     *                      给了就必须与应有的字节数一致
     * @param content       分片字节流，<b>由本方法读完，不负责关闭</b>
     */
    DocChunkVO uploadChunk(String uploadId, int partNumber, long declaredBytes, InputStream content);

    /**
     * 合并分片并创建文档（§3.5.4）。需目标库 {@code WRITE} 及以上（**会重新判一次**）。
     *
     * <p>合并 → 自己算一遍 MD5 与声明值比对 → 落对象存储 → 落库 → 投递 → 清会话。
     * MD5 不符时**保留分片**（重传坏的那一片再合并即可，不用重传整份）。
     *
     * @param fileMd5 可选；为空则用 init 时登记的值。<b>给了就必须与登记值一致</b>
     * @param allowDuplicate 确认重复上传（与直传 {@code upload} 同语义的 {@code 30006} 提醒），
     *                       默认 {@code false}
     */
    DocUploadCompleteVO completeUpload(String uploadId, String fileMd5, boolean allowDuplicate);

    /**
     * 取原始文件（§3.5.10）。需所属库 {@code READ} 及以上。
     *
     * <p>与契约原文的一处差别：§3.5.10 写的是"返回 OSS 预签名 URL"，
     * 而这里<b>直接把字节流出去</b>。原因是本机没有对象存储（{@code infra/oss} 只有本地磁盘实现），
     * 预签名 URL 无从签发；而用一个指向 {@code file://} 的"下载地址"回应前端是行不通的 ——
     * 浏览器会拒绝打开 {@code file://} 链接。
     *
     * <p>换成 MinIO / OSS 之后这里会变成一个"签发 302 到预签名地址"的分支，
     * 但<b>接口形状不变</b>（仍是 {@code GET /api/doc/{id}/download}）：
     * 前端不该因为后端换了存储就改代码。这一点写在这里，免得将来有人以为是"两条不同的接口"。
     */
    DocDownload download(Long id);

    /**
     * 在线预览（§3.5.12，2026-10-25 新增）。需所属库 {@code READ} 及以上。
     *
     * <p>与 {@link #download} 的区别是"给什么"：下载给原始字节，预览给**已经能读的文本**
     * （txt / md / docx 抽正文），或者一个 {@code mode=pdf} 的标记让前端用浏览器渲染。
     * 两者共用同一条权限判定（{@code requireRead}），没有放宽。
     *
     * <p>支持范围是刻意的：只覆盖上传白名单里的 pdf / docx / md / txt。
     * 其它类型返回 {@code mode=unsupported}，让前端提示"下载查看"，
     * 而不是假装能预览、给出一片空白。
     */
    DocPreviewVO preview(Long id);
}
