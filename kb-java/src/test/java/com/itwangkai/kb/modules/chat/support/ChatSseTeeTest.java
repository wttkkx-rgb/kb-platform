package com.itwangkai.kb.modules.chat.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ChatSseTee} 的纯单元测试（不起容器）。
 *
 * <p>这里的断言分两类，各自对着一个"错了不会报错"的失效方式：
 * <ol>
 *   <li><b>字节必须原样转发</b> —— 一旦有人把它写成"解析后重新序列化"，
 *       前端拿到的东西就和直连 kb-ai 不一致了（字段顺序、转义方式都可能变），
 *       而两边的差异不会有任何报错。</li>
 *   <li><b>帧会跨写入边界</b> —— {@code AiClient#relay} 按 2048 字节一块读，
 *       一帧被劈成两半是常态。如果实现对每次 {@code write} 直接解析，
 *       表现是"偶尔某一轮落库缺了正文"，而且只在回答长度恰好跨块时出现。</li>
 * </ol>
 */
@DisplayName("ChatSseTee：原样转发、跨块帧、以及落库要的那几个字段")
class ChatSseTeeTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    /** 一帧的字节形态（与 kb-ai 的 app/sse.py#frame 一致） */
    private static byte[] frame(String event, String dataJson) {
        return ("event: " + event + "\ndata: " + dataJson + "\n\n").getBytes(StandardCharsets.UTF_8);
    }

    private static final byte[] START = frame("start",
            "{\"sessionId\":\"9841\",\"messageId\":\"7001\",\"traceId\":\"t-1\"}");
    private static final byte[] RETRIEVAL = frame("retrieval",
            "{\"segments\":[{\"segmentId\":\"9701\",\"docId\":\"9002\",\"docTitle\":\"研发规范 v1\","
                    + "\"headingPath\":\"一、分支策略\",\"pageNo\":3,\"score\":0.83},"
                    + "{\"segmentId\":\"9702\",\"docId\":\"9002\",\"docTitle\":\"研发规范 v1\","
                    + "\"headingPath\":\"二、发布流程\",\"pageNo\":4,\"score\":0.51}]}");
    private static final byte[] DELTA_1 = frame("delta", "{\"text\":\"按员工手册\"}");
    private static final byte[] DELTA_2 = frame("delta", "{\"text\":\"，年假按工龄计算。\"}");
    private static final byte[] CITATION = frame("citation",
            "{\"citations\":[{\"index\":1,\"docId\":\"9002\",\"docTitle\":\"研发规范 v1\","
                    + "\"headingPath\":\"一、分支策略\",\"pageNo\":3,\"segmentId\":\"9701\","
                    + "\"snippet\":\"满一年五天\",\"pythonAdded\":\"未知字段\"}]}");
    private static final byte[] DONE = frame("done",
            "{\"messageId\":\"7001\",\"latencyMs\":2410,\"rejected\":false,\"finishReason\":\"stop\"}");

    // ---------- 原样转发 ----------

    @Test
    @DisplayName("★ 字节原样转发：出口与入口完全一致（不是「解析后重新序列化」）")
    void forwardsBytesVerbatim() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);
        byte[] all = concat(START, RETRIEVAL, DELTA_1, DELTA_2, CITATION, DONE);

        tee.write(all);

        assertThat(sink.toByteArray()).isEqualTo(all);
        assertThat(sink.toString(StandardCharsets.UTF_8)).isEqualTo(new String(all, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("★ 一帧被劈成两半，照样解析出来（relay 是按 2048 字节一块读的）")
    void frameSplitAcrossWritesIsStillParsed() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);

        byte[] whole = DELTA_1;
        int cut = whole.length / 2;
        tee.write(whole, 0, cut);
        assertThat(tee.collected().answer()).as("前半帧不成帧，不该产出任何正文").isEmpty();

        tee.write(whole, cut, whole.length - cut);

        assertThat(tee.collected().answer()).isEqualTo("按员工手册");
        assertThat(tee.collected().frames()).isEqualTo(1);
    }

    // ---------- 落库要的字段 ----------

    @Test
    @DisplayName("多个 delta 拼成完整正文")
    void deltasAreAccumulated() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);
        tee.write(concat(DELTA_1, DELTA_2));

        assertThat(tee.collected().answer()).isEqualTo("按员工手册，年假按工龄计算。");
    }

    @Test
    @DisplayName("★ citations 只留契约里的七个字段（pythonAdded 这类未知字段被丢掉）")
    void citationsAreNarrowedToContractFields() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);
        tee.write(CITATION);

        String citations = tee.collected().citationsJson();
        assertThat(citations).isNotNull();
        assertThat(citations).contains("\"segmentId\":\"9701\"").contains("\"snippet\":\"满一年五天\"");
        assertThat(citations).as("契约之外的字段不该漏进库里").doesNotContain("pythonAdded");
    }

    @Test
    @DisplayName("retrieval：segmentIds 按顺序收集，topScore 取最大")
    void retrievalIsCollected() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);
        tee.write(RETRIEVAL);

        assertThat(tee.collected().segmentIds()).containsExactly("9701", "9702");
        assertThat(tee.collected().topScore()).isEqualTo(0.83);
        assertThat(tee.collected().hit()).isTrue();
    }

    @Test
    @DisplayName("没有 retrieval 帧 → hit=false、没有片段（拒答与短路都走这条）")
    void missingRetrievalMeansNoHit() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);
        tee.write(concat(START, frame("retrieval", "{\"segments\":[]}"), DELTA_1));

        assertThat(tee.collected().hit()).isFalse();
        assertThat(tee.collected().segmentIds()).isEmpty();
        assertThat(tee.collected().topScore()).isNull();
    }

    @Test
    @DisplayName("done：正常结束 rejected=false；拒答那支 code=40003 也要读进来")
    void doneIsParsed() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);

        tee.write(DONE);
        assertThat(tee.collected().rejected()).isFalse();
        assertThat(tee.collected().doneCode()).isNull();
        assertThat(tee.collected().upstreamLatencyMs()).isEqualTo(2410L);

        ByteArrayOutputStream sink2 = new ByteArrayOutputStream();
        ChatSseTee rejected = new ChatSseTee(sink2, mapper);
        rejected.write(frame("done",
                "{\"messageId\":\"7002\",\"latencyMs\":3,\"rejected\":true,\"reason\":\"no_context\",\"code\":40003}"));
        assertThat(rejected.collected().rejected()).isTrue();
        assertThat(rejected.collected().doneCode()).isEqualTo(40003);
        assertThat(rejected.collected().failed()).isFalse();
    }

    @Test
    @DisplayName("★ error 帧：failed() 为真，且正文保留（§3.6.5 要求的「保留已输出内容」）")
    void errorFrameKeepsPartialAnswer() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);
        tee.write(concat(DELTA_1, frame("error", "{\"code\":40002,\"message\":\"知识库服务暂不可用\"}")));

        assertThat(tee.collected().failed()).isTrue();
        assertThat(tee.collected().errorCode()).isEqualTo(40002);
        assertThat(tee.collected().errorMessage()).isEqualTo("知识库服务暂不可用");
        assertThat(tee.collected().answer()).as("已经吐出去的正文不能丢").isEqualTo("按员工手册");
    }

    // ---------- 容错 ----------

    @Test
    @DisplayName("★ data 不是合法 JSON → 跳过这一帧，别的帧照常解析（不抛、不断流）")
    void malformedDataIsSkippedNotThrown() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);

        tee.write(concat(frame("delta", "{这不是 JSON"), DELTA_2, DONE));

        assertThat(tee.collected().answer()).isEqualTo("，年假按工龄计算。");
        assertThat(tee.collected().frames()).as("坏帧也计数，它确实到了").isEqualTo(3);
    }

    @Test
    @DisplayName("注释帧（心跳）被忽略，不影响后续解析")
    void commentFramesAreIgnored() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);

        tee.write(concat(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8), DELTA_1));

        assertThat(tee.collected().answer()).isEqualTo("按员工手册");
    }

    @Test
    @DisplayName("★ 关闭时还有半帧残留 → 不抛异常（流被截断时也要能把已收到的落库）")
    void truncatedTailDoesNotThrow() throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        ChatSseTee tee = new ChatSseTee(sink, mapper);
        tee.write(concat(DELTA_1, "event: delta\ndata: {\"text\":\"半".getBytes(StandardCharsets.UTF_8)));

        tee.close();

        assertThat(tee.collected().answer()).isEqualTo("按员工手册");
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            buffer.write(part, 0, part.length);
        }
        return buffer.toByteArray();
    }
}
