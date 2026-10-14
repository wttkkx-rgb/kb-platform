package com.itwangkai.kb.modules.internal.service;

import com.itwangkai.kb.modules.internal.dto.RetrievalLogReq;

/**
 * 检索日志落库（文档 §3.7.2）。
 *
 * <p>单独抽接口而不是让 Controller 直接拿 Mapper：{@code modules/kb} 的统计看板（§3.3.6）
 * 将来要读这张表，跨模块只走 Service 接口（§5.3 R2）。现在只有一个写入方，
 * 但接口的边界现在就划好，比以后改 20 处调用便宜。
 *
 * <p><b>不做幂等。</b>日志天然是 append-only，而且文档没有给幂等键 ——
 * 同一 {@code traceId} 可能对应多次检索（一次问答里检索可能调两次）。
 * 这意味着 Python 若重发回调，库里会出现两行。这个取舍写在待定项里，
 * 不做"按 traceId 去重"是因为它会把真实的重试与合法的重复检索混为一谈。
 */
public interface RetrievalLogService {

    /**
     * 落一行检索日志。
     *
     * <p>方法返回 {@code void}：文档没定义这个接口的响应 {@code data}，调用方只看
     * {@code code}。返回值里给个 ID 反而会让 Python 侧以为需要拿它做后续动作。
     *
     * @param req 回调请求体。Bean Validation 已经在 Controller 里挡掉必填字段缺失，
     *            这里只处理"格式合法但值不可用"的降级
     */
    void save(RetrievalLogReq req);
}
