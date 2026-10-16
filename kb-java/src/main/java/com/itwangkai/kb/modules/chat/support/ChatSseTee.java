package com.itwangkai.kb.modules.chat.support;

import com.itwangkai.kb.modules.chat.dto.CitationVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 「把 Python 的 SSE 字节流搬给浏览器」与「把这次回答读回来落库」之间的 tee。
 *
 * <p><b>为什么需要它</b>：{@code AiClient#chat} 刻意只搬字节、不解析事件（那个决定本身是对的
 * —— 让 Java 去理解事件格式就会有两套口径）。但 §3.6.5 要求 Java 侧"落库消息与引用"，
 * 而引用与耗时只存在于流里。于是这里做一次分流：<b>字节原样转发，同时解析一份副本</b>。
 *
 * <p>三条容易写错、且错了不报错的地方：
 * <ol>
 *   <li><b>必须是"转发 + 解析"而不是"解析后重新序列化"</b>。重新序列化会把 Python 发出的
 *       东西改写一遍（字段顺序、转义方式都可能变），而前端拿到的东西就与直连 kb-ai 不一致了。</li>
 *   <li><b>帧会跨写入边界</b>：{@code AiClient#relay} 按 2048 字节一块读，一帧被劈成两半是常态。
 *       所以必须攒缓冲区、按 {@code \n\n} 切完整帧，不能对每次 {@code write} 直接解析。</li>
 *   <li><b>解析失败只能降级、不能抛</b>：一条流已经吐了一部分给浏览器，此时抛异常改变不了
 *       前端已经看到的东西，只会让"落库"整段丢掉。所以解析异常记 WARN、该帧跳过。</li>
 * </ol>
 *
 * <p>它<b>不 flush</b>：{@code AiClient#relay} 每写完一块就 flush 一次，
 * 这里转发到同一个 sink，重复 flush 只是多几次空调用。{@link #flush()} 转发下去即可。
 */
@Slf4j
@RequiredArgsConstructor
public class ChatSseTee extends OutputStream {

    /** 事件名 → 这一帧里的 data（多行 data 按规范用 {@code \n} 拼接后的结果） */
    private static final String FIELD_EVENT = "event";
    private static final String FIELD_DATA = "data";

    private final OutputStream sink;
    private final ObjectMapper objectMapper;

    /** 还没凑成完整帧的尾巴。每写完一块就尽量排空，所以它通常只有几百字节 */
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream(4096);

    private final StringBuilder answer = new StringBuilder();

    private String citationsJson;
    private boolean rejected;
    private Integer doneCode;
    private Integer errorCode;
    private String errorMessage;
    private Long upstreamLatencyMs;
    private int frames;

    /** 召回了哪些切片（落 {@code ai_retrieval_log.segment_ids}） */
    private final List<String> segmentIds = new ArrayList<>();

    /** 召回最高分（落 {@code ai_retrieval_log.top_score}）。没有 score 的片段不参与 */
    private Double topScore;

    // ------------------------------------------------------------------ 转发

    @Override
    public void write(int b) throws IOException {
        sink.write(b);
        pending.write(b);
        drain();
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        sink.write(b, off, len);
        pending.write(b, off, len);
        drain();
    }

    @Override
    public void flush() throws IOException {
        sink.flush();
    }

    @Override
    public void close() throws IOException {
        if (pending.size() > 0) {
            // 一条正常的流不会有残留：kb-ai 的每一帧都以空行结束。留着说明流被截断了
            // （Python 挂了、连接断了）。记 WARN 但不抛 —— 前端那边同样会看到流提前结束。
            log.warn("SSE 流结束时还剩 {} 字节不构成完整帧（流被截断？）：{}",
                    pending.size(), abbreviate(pending.toString(StandardCharsets.UTF_8)));
        }
        sink.close();
    }

    // ------------------------------------------------------------------ 解析

    /**
     * 把缓冲区里已经完整的帧处理掉，留下尾巴。
     *
     * <p>每处理一帧就把缓冲区重置成"剩余部分"，于是下一次写入的扫描范围始终很小 ——
     * 不这么做的话，一条长回答会退化成反复扫描几百 KB（O(n²)）。
     */
    private void drain() {
        byte[] data = pending.toByteArray();
        int from = 0;
        while (true) {
            int end = indexOfBlankLine(data, from);
            if (end < 0) {
                break;
            }
            onFrame(new String(data, from, end - from, StandardCharsets.UTF_8));
            frames++;
            from = end + 2;
        }
        if (from > 0) {
            pending.reset();
            pending.write(data, from, data.length - from);
        }
    }

    /**
     * 找 {@code \n\n}（空行 = 帧结束）。返回第一个 {@code \n} 的下标，没找到返回 -1。
     *
     * <p>只认 {@code \n} 不认 {@code \r\n\r\n}：对端是 {@code kb-ai}，它在
     * {@code app/sse.py#frame} 里写死的就是 {@code \n\n}。把 {@code \r} 也容忍进来会掩盖
     * "某天换了个会加 {@code \r} 的中间层"这件事 —— 那种情况下按 {@code \n\n} 切会切错位置，
     * 而我们希望它被发现，不是被兼容。
     *
     * <p>按字节找而不是按字符找是安全的：{@code 0x0A} 不可能出现在多字节 UTF-8 序列内部。
     */
    private static int indexOfBlankLine(byte[] data, int from) {
        for (int i = from; i + 1 < data.length; i++) {
            if (data[i] == '\n' && data[i + 1] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /** 解析一帧（不含结尾空行）。任何解析失败都降级成 WARN + 跳过。 */
    private void onFrame(String frame) {
        String event = null;
        StringBuilder data = new StringBuilder();
        for (String line : frame.split("\n", -1)) {
            if (line.isEmpty() || line.startsWith(":")) {
                continue; // 空行与注释帧（心跳）都忽略
            }
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1); // 规范：冒号后那个空格是分隔符，不属于值
            }
            if (FIELD_EVENT.equals(field)) {
                event = value;
            } else if (FIELD_DATA.equals(field)) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(value);
            }
        }
        if (event == null) {
            log.warn("SSE 帧没有 event 字段，跳过：{}", abbreviate(frame));
            return;
        }
        handle(event, data.toString());
    }

    private void handle(String event, String data) {
        try {
            switch (event) {
                case SseEvents.DELTA -> {
                    ChatSseInbound.Delta delta = objectMapper.readValue(data, ChatSseInbound.Delta.class);
                    if (delta != null && delta.text() != null) {
                        answer.append(delta.text());
                    }
                }
                case SseEvents.CITATION -> {
                    ChatSseInbound.CitationBox box =
                            objectMapper.readValue(data, ChatSseInbound.CitationBox.class);
                    List<CitationVO> citations = box == null ? null : box.citations();
                    citationsJson = citations == null || citations.isEmpty()
                            ? null : objectMapper.writeValueAsString(citations);
                }
                case SseEvents.DONE -> {
                    ChatSseInbound.Done done = objectMapper.readValue(data, ChatSseInbound.Done.class);
                    if (done != null) {
                        rejected = Boolean.TRUE.equals(done.rejected());
                        doneCode = done.code();
                        upstreamLatencyMs = done.latencyMs();
                    }
                }
                case SseEvents.ERROR -> {
                    // error 之后 Python 不会再发 done，这一轮就是失败的
                    ChatSseInbound.ErrorFrame error =
                            objectMapper.readValue(data, ChatSseInbound.ErrorFrame.class);
                    if (error != null) {
                        errorCode = error.code();
                        errorMessage = error.message();
                    }
                }
                case SseEvents.RETRIEVAL -> {
                    ChatSseInbound.RetrievalBox box =
                            objectMapper.readValue(data, ChatSseInbound.RetrievalBox.class);
                    if (box != null && box.segments() != null) {
                        for (ChatSseInbound.RetrievalBox.Item item : box.segments()) {
                            if (item == null) {
                                continue;
                            }
                            if (item.segmentId() != null) {
                                segmentIds.add(item.segmentId());
                            }
                            if (item.score() != null && (topScore == null || item.score() > topScore)) {
                                topScore = item.score();
                            }
                        }
                    }
                }
                default -> {
                    // start / stage 不参与落库（start 的 messageId 是我们自己传下去的，
                    // stage 是纯过程提示）
                }
            }
        } catch (RuntimeException e) {
            log.warn("SSE 帧解析失败，跳过该帧 event={}（流已转发给前端，不能因此中断）：{} | 原文={}",
                    event, e.getMessage(), abbreviate(data));
        }
    }

    // ------------------------------------------------------------------ 结果

    /** 这一轮从流里读回来的东西。 */
    public record Collected(String answer, String citationsJson, boolean rejected,
                            Integer doneCode, Integer errorCode, String errorMessage,
                            Long upstreamLatencyMs, List<String> segmentIds, Double topScore,
                            int frames) {

        /** 这一轮有没有失败（收到了 {@code error} 帧） */
        public boolean failed() {
            return errorCode != null;
        }

        /** 有没有召回（{@code ai_retrieval_log.hit} 的来源） */
        public boolean hit() {
            return !segmentIds.isEmpty();
        }

        /**
         * 可见范围为空时 Java 自己产出的拒答：没有召回、没有引用、没有错误、也没有对端耗时。
         *
         * <p>写成一个具名工厂而不是让调用方 `new Collected(..., null, null, ...)`：
         * 那个位置参数序列有十个，手写必错，而且错了不报错（只是某一列落了个错值）。
         */
        public static Collected preFlightRejection(String answer) {
            return new Collected(answer, null, true, SseEvents.NO_CONTEXT_CODE,
                    null, null, null, List.of(), null, 0);
        }

        /**
         * 出站失败之后，把错误信息补进<b>已经观察到的</b>结果 —— 已经收到的正文与片段要留着
         * （§3.6.5：失败时前端"保留已输出内容"，库里也该留下同一份）。
         */
        public Collected withError(int code, String message) {
            return new Collected(answer, citationsJson, rejected, doneCode, code, message,
                    upstreamLatencyMs, segmentIds, topScore, frames);
        }

        /**
         * 连响应输出流都没拿到（客户端在第一个字节之前就断了）：这一轮什么都没送出去。
         *
         * <p>仍然返回一个"失败"的结果而不是抛异常，是为了让收尾照常执行 ——
         * 否则占位行永远是空正文、检索日志也少一条，而这两件事都看不出来。
         */
        public static Collected streamNotOpened(int code, String message) {
            return new Collected("", null, false, null, code, message, null, List.of(), null, 0);
        }
    }

    public Collected collected() {
        return new Collected(answer.toString(), citationsJson, rejected,
                doneCode, errorCode, errorMessage, upstreamLatencyMs,
                List.copyOf(segmentIds), topScore, frames);
    }

    /** 已经解析出的正文（{@code error} 帧之后也要落库，所以要在 close 前能取） */
    public String answer() {
        return answer.toString();
    }

    /** 收到过多少完整帧。0 且没有异常，基本只有一个解释：对端一个字节都没发 */
    public int frames() {
        return frames;
    }

    private static String abbreviate(String raw) {
        int limit = 200;
        return raw.length() <= limit ? raw : raw.substring(0, limit) + "...";
    }
}
