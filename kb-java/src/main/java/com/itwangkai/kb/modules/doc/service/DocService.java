package com.itwangkai.kb.modules.doc.service;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.modules.doc.dto.DocDetailVO;
import com.itwangkai.kb.modules.doc.dto.DocDownload;
import com.itwangkai.kb.modules.doc.dto.DocQuery;
import com.itwangkai.kb.modules.doc.dto.DocSegmentVO;
import com.itwangkai.kb.modules.doc.dto.DocStatusSnapshot;
import com.itwangkai.kb.modules.doc.dto.DocUploadForm;
import com.itwangkai.kb.modules.doc.dto.DocUploadVO;
import com.itwangkai.kb.modules.doc.dto.DocVO;
import com.itwangkai.kb.modules.doc.dto.ReindexVO;

/**
 * 文档元数据服务。文档 §3.5.5 ~ §3.5.9。
 *
 * <p><b>这里只有"元数据侧"的五个接口。</b> §3.5 一共有十一个，另外六个做不了，
 * 原因各不相同，都不是"还没写"：
 * <ul>
 *   <li>§3.5.1 ~ §3.5.4（小文件直传 / 分片上传的 init、上传、合并）需要对象存储，
 *       {@code infra/oss} 还没建，本机也没有 MinIO（没有 Docker）。</li>
 *   <li>§3.5.10（下载地址）需要 OSS 预签名 URL，同上。</li>
 *   <li>§3.5.11（取单个切片原文）要调 Python 的 {@code /ai/segment}，
 *       {@code kb-ai} 目录都还没建。</li>
 * </ul>
 * 所以现在的状态是：<b>能读能删能重建，但没有任何一条路径能把文档"造"出来</b> ——
 * 造文档要靠上传，而上传卡在 OSS 上。这一段在接口文档里是 Step 1 的内容，
 * 本轮的定位是"把不依赖基础设施的那一半先做实"。
 *
 * <p><b>权限分工</b>（§3.5 各接口的"认证"行）：
 * <ul>
 *   <li>读（列表 / 详情 / 状态）→ 所属库 {@code READ} 及以上</li>
 *   <li>写（删除 / 重建索引）→ 所属库 {@code WRITE} 及以上</li>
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
}
