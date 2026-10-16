package com.itwangkai.kb.modules.chat.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ChatSseWriter} 的纯单元测试（不起容器）。
 *
 * <p><b>为什么这几条必须在字节层面断言，而不是"解析回来对得上就行"</b>：
 * SSE 有两条规则是"错了不报错、只表现成前端偶发不显示"的 ——
 * {@code data} 必须单行、帧必须以空行结束。一个宽容的解析器能把坏帧也解出来，
 * 所以"能解回来"证明不了这两条成立。这里直接看原始字符串：
 * 帧尾巴是不是 {@code \n\n}、每一帧是不是只有一行 {@code data:}。
 *
 * <p><b>中文那条同理</b>：把"未找到"写成反斜杠加四位十六进制的转义形态之后，
 * {@code json.loads} 解出来的东西完全一样，round-trip 用例在转义与不转义时都是绿的。
 * 但 Java 侧只搬字节不解析，日志与抓包里看到的是一串转义码而不是汉字 ——
 * 所以它必须单独断言（同 {@code LESSONS} 里"语义等价测不出形态属性"那条）。
 */
@DisplayName("ChatSseWriter：帧的两条硬规则、中文不转义、短路拒答流")
class ChatSseWriterTest {

    private final ChatSseWriter writer = new ChatSseWriter(JsonMapper.builder().build());

    private String write(String event, Object payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.frame(out, event, payload);
        return out.toString(StandardCharsets.UTF_8);
    }

    // ---------- 帧的结构 ----------

    @Test
    @DisplayName("★ 帧就是 event 行 + 单行 data 行 + 空行（结尾那两个换行不能少）")
    void frameHasExactShape() throws IOException {
        String frame = write(SseEvents.DELTA, Map.of("text", "年假"));

        assertThat(frame).startsWith("event: delta\ndata: ");
        assertThat(frame).endsWith("}\n\n");
        // 结尾两个换行 = 一个空行。少了它客户端会一直等下一行（表现是"第一个事件到了、后面的全没到"）
        assertThat(frame).endsWith("\n\n");
        assertThat(frame.split("\n", -1)).hasSize(4);
    }

    @Test
    @DisplayName("★ 正文里带换行也不会把 data 拆成两行（Jackson 会转义成 \\n）")
    void payloadNewlinesDoNotBreakTheSingleDataLine() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", "第一行\n第二行\r\n第三行");
        writer.frame(out, SseEvents.DELTA, payload);
        String frame = out.toString(StandardCharsets.UTF_8);

        long dataLines = frame.lines().filter(line -> line.startsWith("data:")).count();
        assertThat(dataLines).as("一个帧里只能有一行 data:").isEqualTo(1);
        assertThat(frame.lines().filter(line -> line.startsWith("event:"))).hasSize(1);
    }

    @Test
    @DisplayName("★ 中文原样发出，不是 \\uXXXX（Java 只搬字节，日志里要能直接读）")
    void chineseIsNotEscaped() throws IOException {
        String frame = write(SseEvents.DELTA, Map.of("text", SseEvents.NO_CONTEXT_TEXT));

        assertThat(frame).contains(SseEvents.NO_CONTEXT_TEXT);
        assertThat(frame).as("出现 \\u672a 说明被转义了，日志与抓包里读不了").doesNotContain("\\u672a");
    }

    @Test
    @DisplayName("每写一帧都 flush（不刷的话前端看到的是「卡很久、然后一大段一次出现」）")
    void frameFlushes() throws IOException {
        FlushCountingStream out = new FlushCountingStream();
        writer.frame(out, SseEvents.DELTA, Map.of("text", "x"));
        assertThat(out.flushes).isEqualTo(1);
    }

    // ---------- 短路拒答流 ----------

    @Test
    @DisplayName("★ 短路拒答：四帧，顺序 start → retrieval → delta → done；done 带 rejected + code=40003")
    void preFlightRejectionShape() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writePreFlightRejection(out, "9841", "9841", "trace-1", 12);
        String raw = out.toString(StandardCharsets.UTF_8);

        List<String> events = raw.lines()
                .filter(line -> line.startsWith("event:"))
                .map(line -> line.substring("event:".length()).trim())
                .toList();
        assertThat(events).containsExactly("start", "retrieval", "delta", "done");

        assertThat(raw).contains("\"segments\":[]");
        assertThat(raw).contains("\"rejected\":true");
        assertThat(raw).contains("\"code\":" + SseEvents.NO_CONTEXT_CODE);
        assertThat(raw).contains("\"reason\":\"" + SseEvents.REASON_NO_CONTEXT + "\"");
        assertThat(raw).as("帧结尾的空行").endsWith("\n\n");
    }

    @Test
    @DisplayName("短路流里没有 start 之前的 stage —— 我们真的没检索，发「正在检索…」是假话")
    void preFlightRejectionHasNoStageFrames() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writePreFlightRejection(out, "9841", "9841", "trace-1", 12);
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("event: stage");
    }

    @Test
    @DisplayName("start 帧把 sessionId / messageId / traceId 原样带出去（前端靠它建占位气泡）")
    void preFlightRejectionStartCarriesIds() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writePreFlightRejection(out, "9841", "1234567890123456789", "trace-abc", 12);
        String raw = out.toString(StandardCharsets.UTF_8);

        assertThat(raw).contains("\"sessionId\":\"9841\"");
        assertThat(raw).contains("\"messageId\":\"1234567890123456789\"");
        assertThat(raw).contains("\"traceId\":\"trace-abc\"");
    }

    @Test
    @DisplayName("error 帧只有 code 与 message —— 不把异常原文塞进去（§4.4 不直抛）")
    void errorFrameShape() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.writeError(out, 40002, "知识库服务暂不可用");
        String raw = out.toString(StandardCharsets.UTF_8);

        assertThat(raw).startsWith("event: error\ndata: ");
        assertThat(raw).contains("\"code\":40002");
        assertThat(raw).contains("知识库服务暂不可用");
        assertThat(raw).endsWith("\n\n");
    }

    /** 只数 flush 次数的输出流。 */
    private static final class FlushCountingStream extends ByteArrayOutputStream {
        private int flushes;

        @Override
        public void flush() throws IOException {
            flushes++;
            super.flush();
        }
    }
}
