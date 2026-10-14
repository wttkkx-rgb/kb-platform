package com.itwangkai.kb.modules.doc.service;

import com.itwangkai.kb.modules.doc.dto.IngestCallbackReq;
import com.itwangkai.kb.modules.doc.dto.IngestCallbackVO;

/**
 * 文档解析/向量化回调（文档 §3.7.1）的业务入口。
 *
 * <p>放在 {@code modules/doc} 而不是 {@code modules/internal}：{@code modules/internal}
 * 是<b>传输入口</b>（网关封禁路径、鉴权方式都与对外接口不同），而"一条回调到底该不该
 * 落到 {@code kb_doc} 上"是文档域自己的规则，Step 3 的 {@code /api/doc} 也要用它。
 * 跨模块调用只走 Service 接口（§5.3 R2），所以 Controller 只做参数校验与组装。
 */
public interface DocIngestService {

    /**
     * 处置一条 ingest 回调。
     *
     * <p><b>这个方法不做幂等去重表，靠的是 {@code kb_doc} 上的两个值：</b>
     * {@code index_version} 判"这是不是当前这一版"，{@code status} 判"这一步值不值得再走一遍"。
     * 再加 {@code WHERE} 里的乐观锁兜住并发。三者的顺序不能换，理由见实现类。
     *
     * <p>返回 {@link IngestCallbackVO} 而不是抛异常，是因为"旧版本回调""重复回调"
     * 都是<b>正常</b>结果（文档要求重复回调返回 {@code accepted: true}），
     * 用异常表达会让它们混进错误日志。
     *
     * @param req 回调请求体。{@code status} 不在枚举内、或 {@code FAILED} 却没带
     *            {@code errorMessage} 时抛 {@code BizException(10001)} ——
     *            这两条是调用方的契约错误，不该被静默收下
     */
    IngestCallbackVO apply(IngestCallbackReq req);
}
