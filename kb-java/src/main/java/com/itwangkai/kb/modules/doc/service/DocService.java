package com.itwangkai.kb.modules.doc.service;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.modules.doc.dto.DocDetailVO;
import com.itwangkai.kb.modules.doc.dto.DocQuery;
import com.itwangkai.kb.modules.doc.dto.DocStatusSnapshot;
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
}
