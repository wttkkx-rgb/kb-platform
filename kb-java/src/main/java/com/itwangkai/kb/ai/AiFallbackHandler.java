package com.itwangkai.kb.ai;

import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;

/**
 * 把"调 Python 失败了"翻译成业务语义（文档 §4.4 的「降级」与「异常翻译」两行）。
 *
 * <p>文档 §5.1 的目录树里这个类叫 {@code AiFallbackHandler}，职责写的是「超时/不可用降级」。
 * 文档提到过 {@code AiErrorCode}，这里<b>没有</b>再建一个枚举：4xxxx 段已经落在
 * {@link ResultCode} 的 {@code AI_TIMEOUT} / {@code AI_UNAVAILABLE} 上，
 * 为同一套数字维护两份定义，迟早会出现"改了这边忘了那边"。
 *
 * <p><b>三件必须做对的事</b>：
 * <ol>
 *   <li><b>不把 Python 的异常直抛前端</b>（文档 §4.4 明写）。用户看到的是中文文案，
 *       技术细节只进日志，靠 traceId 串起来。</li>
 *   <li><b>40001 与 40002 要分清楚</b>。超时是"对方还在算"，暂不可用是"对方根本没接住"，
 *       两者的下一步动作完全不同（前者可以稍后重试，后者要先看 Python 起没起）。</li>
 *   <li><b>不属于出站故障的异常别套 40002 的帽子</b>。序列化失败、代码里的 NPE
 *       如果也被翻译成「知识库服务暂不可用」，排查的人会一头扎进 Python 侧，
 *       而问题其实在 Java 这边 —— 所以那种情况原样抛出，让它变成 99999 + 一条带堆栈的 ERROR。</li>
 * </ol>
 */
@Slf4j
@Component
public class AiFallbackHandler {

    /** 错误响应体最多记这么长，只是给人看个大概，别把日志撑爆 */
    private static final int BODY_SNIPPET_LIMIT = 512;

    /**
     * 这次失败值不值得重试。
     *
     * <p><b>只在"连接都没建立起来"这类失败上重试</b>，判据是三条：
     * <ul>
     *   <li>已经是 {@link BizException} → 业务结论，不重试；</li>
     *   <li><b>超时不重试</b>：读超时的含义是"请求已经被 Python 收下、只是还没算完"，
     *       重发一次会让同一份文档被投递两次、向量写两遍（文档 §4.4「防双重重试导致重复计费、
     *       重复写向量」的同一考虑）。这一条是本类最值钱的地方；</li>
     *   <li>对方<b>答了</b>（4xx/5xx，{@link RestClientResponseException}）→ 重试还是同一个结果，
     *       只会让它再算一遍。</li>
     * </ul>
     * 剩下的 {@link ResourceAccessException}（连接被拒、连接中途断掉）才是可重试的那类。
     */
    public boolean isRetryable(RuntimeException cause) {
        if (cause instanceof BizException || cause instanceof RestClientResponseException) {
            return false;
        }
        if (isTimeout(cause)) {
            return false;
        }
        return cause instanceof ResourceAccessException;
    }

    /**
     * 翻译成 {@link BizException}。返回的异常<b>用 {@link ResultCode} 自带的中文文案</b>，
     * 不拼技术细节 —— 这个 message 会原样出现在响应体里给用户看。
     *
     * @throws RuntimeException 不是出站故障时原样抛出（见类注释第 3 条）
     */
    public BizException translate(String operation, RuntimeException cause) {
        if (cause instanceof BizException biz) {
            return biz;
        }
        if (isTimeout(cause)) {
            log.warn("调用 Python 的 {} 超时：{}", operation, describe(cause));
            return new BizException(ResultCode.AI_TIMEOUT);
        }
        if (cause instanceof RestClientResponseException responseException) {
            // Python 答了，只是答的不是成功 —— 状态码和响应体是排查的全部线索，必须记下来
            log.error("Python 的 {} 返回错误状态 {}，响应体：{}",
                    operation,
                    responseException.getStatusCode(),
                    snippet(responseException.getResponseBodyAsString()),
                    responseException);
            return new BizException(ResultCode.AI_UNAVAILABLE);
        }
        if (cause instanceof ResourceAccessException) {
            log.error("连不上 Python 的 {}（{}）：服务没起、地址配错、或网络不通",
                    operation, describe(cause), cause);
            return new BizException(ResultCode.AI_UNAVAILABLE);
        }
        // 到这里说明不是"出站调用失败"（更可能是 Java 这边的 bug），换回 99999 + 完整堆栈更有用
        throw cause;
    }

    /** 沿 cause 链找超时。JDK 的 {@code HttpClient} 抛 {@code HttpTimeoutException}，老实现抛 {@code SocketTimeoutException}。 */
    private static boolean isTimeout(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof HttpTimeoutException || current instanceof SocketTimeoutException) {
                return true;
            }
            if (current == current.getCause()) {
                break;
            }
        }
        return false;
    }

    private static String describe(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    private static String snippet(String body) {
        if (body == null) {
            return "<空>";
        }
        return body.length() <= BODY_SNIPPET_LIMIT ? body : body.substring(0, BODY_SNIPPET_LIMIT) + "…";
    }
}
