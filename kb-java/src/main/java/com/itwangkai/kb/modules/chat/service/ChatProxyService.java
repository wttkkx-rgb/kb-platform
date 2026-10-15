package com.itwangkai.kb.modules.chat.service;

import com.itwangkai.kb.modules.chat.dto.RetrieveDebugReq;
import com.itwangkai.kb.modules.chat.dto.RetrieveDebugVO;

/**
 * 问答与检索的转发服务。文档 §3.6.5（SSE 问答）/ §3.6.6（检索调试）。
 *
 * <p><b>本轮只有 §3.6.6</b>。§3.6.5 是项目核心接口，它多出来的三件事都还没做，
 * 而且每一件都是独立的一块，不是"顺手写下"：
 * <ol>
 *   <li><b>SSE 事件解析</b>：{@code AiClient#chat} 现在只搬字节不解析事件，
 *       而落库需要从 {@code start} 取 messageId、从 {@code citation} 取引用、从 {@code done} 取耗时与拒答标记。
 *       要在"透传"与"解析"之间做个 tee，写错了表现是前端拿到正常回答、库里却是空的。</li>
 *   <li><b>消息落库</b>：user 消息在请求进来时写、assistant 在流结束时写，
 *       两笔写入跨越整个流式请求，事务边界与失败补偿都要设计。</li>
 *   <li><b>标题改写</b>：§3.6.1 说"首轮问答后自动改写为问题摘要"，改写规则本身还没定。</li>
 * </ol>
 * 这里不占位：{@code POST /api/ai/chat} 现在是 404，不是"返回空 SSE 流"。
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
