package com.itwangkai.kb.modules.chat.service;

import com.itwangkai.kb.modules.chat.dto.RetrieveDebugReq;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugVO;

/**
 * 检索转发服务（文档 §3.6.6 检索调试）。
 *
 * <p><b>§3.6.5 的 SSE 问答不在这里，在 {@link ChatStreamService}</b>。
 * 拆开不是"文件太长了"，而是两者的依赖面差得远：这里只调一次 Python 就结束；
 * 问答要读会话与消息、要写 SSE 帧、要落库、要写检索日志。
 * 合在一起的话，改一个 SSE 事件字段就得连带重跑"越权 kbId 被忽略"这类权限断言。
 *
 * <p>两者共用同一份"可见范围"算法（{@code VisibleScopeResolver}）——
 * 权限边界不能有两份实现，那会造出"检索调试查不到、问答却答得出来"这种没人能解释的差别。
 */
public interface ChatProxyService {

    /**
     * 检索调试（§3.6.6）：只检索不生成，把"检索到了什么、分数多少"摊开。
     *
     * <p>Java 侧的职责是<b>强制注入权限过滤</b>：算出可见的部门与知识库，
     * 与调用方传来的 {@code kbIds} 求交集，再交给 Python（§4.2 的硬性要求：
     * 过滤必须落在向量检索层，不能先全量召回再在 Java 侧筛）。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 参数非法 {@code 10001}；
     *         Python 超时 {@code 40001}、不可用 {@code 40002}
     */
    RetrieveDebugVO retrieve(RetrieveDebugReq req);
}
