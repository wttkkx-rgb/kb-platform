package com.itwangkai.kb.modules.chat.service;

import com.itwangkai.kb.modules.chat.dto.ChatReq;
import jakarta.servlet.http.HttpServletResponse;

/**
 * RAG 问答（文档 §3.6.5）—— <b>SSE 流式，Java 只做透传与落库</b>。
 *
 * <p><b>为什么单独一个接口，而不并进 {@code ChatProxyService}</b>：两者共用"可见范围"的
 * 算法（{@code VisibleScopeResolver}），但依赖面完全不同 —— 检索调试只调一次 Python 就结束了，
 * 问答要读会话与消息、要写 SSE、要落库、要写检索日志（依赖 8 个 Bean）。
 * 合并的代价是"改 SSE 事件格式要连带重跑会话归属那几条断言"，
 * 而那几条断的是权限边界，不该被别的东西牵着走。
 *
 * <p><b>{@code 响应头为什么由本层设，而不是 Controller</b>：那些头就是"开流"这件事本身，
 * 而只有本层知道什么时候开流（校验 / 会话 / 可见范围都过了、真的准备写第一个字节时）。
 * 提前设在 Controller 会有一个真机踩到的后果：{@code Content-Type} 一旦成了
 * {@code text/event-stream}，后面任何异常都无法再渲染成 JSON（见接口的失败约定）。
 *
 * <p><b>失败为什么分两种形态</b>：
 * <ul>
 *   <li><b>开流之前</b>（参数错、会话不是你的、可见范围算不出来）→ 照常
 *       <b>HTTP 状态码 + JSON</b>。这与 {@code /api/chat/sessions/**} 的口径一致，
 *       也让 {@code curl} / 脚本 / 未来的前端能一眼看出哪里错了。
 *       <b>注意</b>：这条路径不能在服务端依赖客户端的 {@code Accept} 头来渲染 ——
 *       按 §3.6.5 写的客户端会带 {@code Accept: text/event-stream}，Spring 的内容协商
 *       会因为"没有能把 JSON 写成事件流的转换器"而失败（真机实测：变成 500 + 默认错误页）。
 *       处置见 {@code AiProxyController} 的局部异常处理器。</li>
 *   <li><b>开流之后</b>（{@code 40001} / {@code 40002}）→ 流内的 {@code error} 事件。
 *       §3.6.5 的失败清单就是这么定的。</li>
 * </ul>
 */
public interface ChatStreamService {

    /**
     * 跑完一轮问答：鉴权 → 会话 → 可见范围 → 历史 → 落库 → 开流 → 透传 → 收尾。
     *
     * <p><b>整条链路都在调用方的线程上完成</b>（不切换到异步线程）。两个原因都写在代码里：
     * 出站透传 {@code X-Trace-Id} 读的是 MDC（{@code OutboundTraceInterceptor} 的类注释
     * 明确写了"出站调用必须在请求线程上发起"），而登录态 {@code UserContext} 同样是 ThreadLocal。
     * 代价是一次问答占住一个容器线程 —— 换成异步线程要自己把这套上下文搬过去，
     * 而搬错的表现是"日志里 traceId 全变成 -"，排查时比线程占用难查得多。
     *
     * <p>方法<b>不抛 IOException</b>：开流之后的 IO 失败（最常见的是用户关掉页面）
     * 已经无法告诉调用方，内部记 WARN 并把"已经收到的部分正文"落库 ——
     * 抛出去只会让这一轮在库里留下一行空正文。
     *
     * @param req      请求体（已过 Bean Validation）
     * @param response 响应。**由本方法设置状态码与 SSE 响应头**（见接口注释）
     * @throws com.itwangkai.kb.common.exception.BizException 参数非法 {@code 10001}、
     *         会话不存在 {@code 10004}、不属于当前用户 {@code 10003}
     */
    void chat(ChatReq req, HttpServletResponse response);
}
