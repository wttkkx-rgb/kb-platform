package com.itwangkai.kb.modules.chat.support;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把一帧 SSE 写成字节。<b>Java 侧唯一产出 SSE 的地方</b>。
 *
 * <p>为什么要有一个"Java 自己产出 SSE"的地方 —— 正常链路（生成/拒答）的流全部由
 * Python 的 {@code kb-ai} 产出、Java 只搬字节（见 {@code AiClient#chat}）。只有两种情形
 * Java 必须自己写：
 * <ol>
 *   <li><b>可见范围为空时的短路拒答</b>（{@link #writePreFlightRejection}）——
 *       §4.2 的硬性要求是"空集合不能下发给 Python"（对面可能理解成"不过滤"= 全库检索），
 *       所以这一轮压根不会调 Python，拒答流只能自己产。</li>
 *   <li><b>出站调用失败时的 {@code error} 帧</b>（{@link #writeError}）——
 *       §3.6.5 明确把失败表达成流内的 {@code error} 事件，且失败时 Java 已经把
 *       {@code Content-Type} 设成了 {@code text/event-stream}，此时再让全局异常处理器
 *       去写 JSON 会得到"SSE 的内容类型 + JSON 的身子"，浏览器侧的解析器直接报错。</li>
 * </ol>
 *
 * <p><b>两条"错了不会报错、只表现成前端偶发不显示"的规则，都在 {@link #frame} 里管住</b>
 * （与 {@code kb-ai/app/sse.py#frame} 同构）：
 * <ol>
 *   <li>{@code data} 必须<b>单行</b> —— 同帧多个 {@code data:} 行会被客户端用 {@code \n} 拼起来。
 *       Jackson 的 {@code writeValueAsString} 天然会把字符串里的换行转义成 {@code \n}，
 *       所以这条由序列化器保证；下面的检查是防"哪天有人绕过它直接拼字符串"。</li>
 *   <li>帧必须<b>以空行结束</b> —— 少了它客户端会一直等下一行。</li>
 * </ol>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatSseWriter {

    /** 与 {@code kb-ai/app/sse.py} 的 {@code SSE_MEDIA_TYPE} 一致 */
    public static final String CONTENT_TYPE = "text/event-stream;charset=UTF-8";

    private final ObjectMapper objectMapper;

    /**
     * 写一帧并<b>立刻 flush</b>。
     *
     * <p>每帧都 flush 不是谨慎而是必需：不刷的话字节会攒在容器/内核缓冲里，
     * 前端看到的是"卡了很久、然后一整段突然出现"，流式输出就白做了
     * （同 {@code AiClient#relay} 里那条注释）。
     */
    public void frame(OutputStream out, String event, Object payload) throws IOException {
        String line;
        try {
            line = objectMapper.writeValueAsString(payload);
        } catch (RuntimeException e) {
            // 序列化失败只可能是"payload 里有不可序列化的东西"，那是 Java 侧的 bug。
            // 包成 IOException：调用方（透传负责）统一按"这条流坏了"处理，不必分两种异常。
            throw new IOException("SSE 帧序列化失败 event=" + event, e);
        }
        if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) {
            // 走到这里说明有人把预先拼好的字符串塞进 payload 了。不抛异常的话，
            // 这一帧会被客户端拆成两段 data，前端只会"偶发不显示"—— 那种问题极难查。
            throw new IllegalStateException(
                    "SSE 的 data 出现原始换行，事件=" + event + "。payload 应当是对象，由本方法序列化。");
        }
        out.write(("event: " + event + "\ndata: " + line + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * 可见范围为空时的拒答流（**不调 Python**）。
     *
     * <p>与 Python 的拒答流是同一套事件名与字段——但<b>少了两个 {@code stage} 帧</b>，
     * 这是刻意的：{@code stage} 是"正在检索…"这类纯过程提示，而我们真的没有检索，
     * 发出去就是一句假话。前端不该依赖它（§3.6.5 把它标成过程提示）。
     * 拒答的语义只由 {@code done.rejected} + {@code done.code} 表达，两者都在。
     *
     * <p>真机验收脚本会把这条流与"直连 kb-ai 且 {@code kbIds} 为空"产出的事流做逐项比对，
     * 保证两边不会各自漂移。
     */
    public void writePreFlightRejection(OutputStream out, String sessionId, String messageId,
                                       String traceId, long latencyMs) throws IOException {
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("sessionId", sessionId);
        start.put("messageId", messageId);
        start.put("traceId", traceId);
        frame(out, SseEvents.START, start);

        frame(out, SseEvents.RETRIEVAL, Map.of("segments", List.of()));

        frame(out, SseEvents.DELTA, Map.of("text", SseEvents.NO_CONTEXT_TEXT));

        writeRejectionDone(out, messageId, latencyMs);
    }

    /** 拒答的 {@code done} 帧。单独抽出来是因为短路路径与"Python 报了拒答之后"都可能要用 */
    public void writeRejectionDone(OutputStream out, String messageId, long latencyMs) throws IOException {
        Map<String, Object> done = new LinkedHashMap<>();
        done.put("messageId", messageId);
        done.put("latencyMs", latencyMs);
        done.put("rejected", true);
        done.put("reason", SseEvents.REASON_NO_CONTEXT);
        done.put("code", SseEvents.NO_CONTEXT_CODE);
        frame(out, SseEvents.DONE, done);
    }

    /**
     * {@code error} 帧。{@code code} 用 {@code ResultCode} 的码（{@code 40001} 超时 /
     * {@code 40002} 不可用 / {@code 10003} 越权…），前端按码决定提示语。
     *
     * <p><b>不把异常原文塞进 message</b>：§4.4 明确"不把 Python 异常直抛前端"，
     * 技术细节进日志、靠 traceId 串。
     */
    public void writeError(OutputStream out, int code, String message) throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("message", message);
        frame(out, SseEvents.ERROR, payload);
    }
}
