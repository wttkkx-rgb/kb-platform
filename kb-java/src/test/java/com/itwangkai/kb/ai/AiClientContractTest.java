package com.itwangkai.kb.ai;

import com.itwangkai.kb.ai.dto.AiChatReq;
import com.itwangkai.kb.ai.dto.AiIngestReq;
import com.itwangkai.kb.ai.dto.AiIngestResp;
import com.itwangkai.kb.ai.dto.AiPurgeReq;
import com.itwangkai.kb.ai.dto.AiPurgeResp;
import com.itwangkai.kb.ai.dto.AiRetrieveReq;
import com.itwangkai.kb.ai.dto.AiRetrieveResp;
import com.itwangkai.kb.ai.dto.AiSegment;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.trace.OutboundTraceInterceptor;
import com.itwangkai.kb.common.trace.TraceId;
import com.itwangkai.kb.config.RestClientConfig;
import com.itwangkai.kb.config.properties.InternalProperties;
import com.itwangkai.kb.support.StubHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * {@link AiClient} 与 Python 的契约验收（文档 §4.1 / §4.2 / §4.3 / §4.4）。
 *
 * <p><b>没有 Python 侧也能验</b>：这里真起一个 HTTP 桩（{@link StubHttpServer}），
 * 断言的是"Java 到底发出去了什么、拿到什么之后做了什么"，这几件事恰好是最容易写错、
 * 也最难在联调时发现的：
 * <ol>
 *   <li><b>线上字段名</b>：文档 §4.1 的 12 个字段一个不多一个不少（{@code containsOnlyKeys}）。</li>
 *   <li><b>{@code X-Trace-Id} 透传</b>：这是文档 §4.4 的"全程透传"，也是之前只做了一半的那一环。</li>
 *   <li><b>超时 → 40001、不可用 → 40002</b>，且两种都不能把技术细节写进给用户看的文案。</li>
 *   <li><b>什么时候重试、什么时候不重试</b>：读超时**不重试**（靠桩上的请求计数证明），
 *       连接期失败**重试一次**（靠自己数 TCP 连接数证明）。这两条方向相反，最容易写反。</li>
 * </ol>
 *
 * <p>装配走真实的 {@link RestClientConfig}（不是测试里另拼一个 RestClient），
 * 这样"配置怎么绑、拦截器有没有挂上"也在被测范围内。
 */
@DisplayName("AiClient ↔ Python 契约（真起桩）")
class AiClientContractTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * 桩里用的共享密钥。它与 {@code kb.internal.token} 是<b>同一个值</b>（kb-ai 侧
     * 校验的就是这个），所以这里必须真的绑进 {@link InternalProperties}，
     * 否则 {@code AiClient} 装配不起来 —— 那本来就是想让它"缺了就起不来"的性质。
     */
    private static final String INTERNAL_TOKEN = "kb-platform-test-only-internal-token-0123456789";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RestClientConfig.class)
            .withBean(OutboundTraceInterceptor.class)
            .withBean(AiFallbackHandler.class)
            .withBean(AiClient.class)
            .withBean(InternalProperties.class, () -> {
                InternalProperties properties = new InternalProperties();
                properties.setToken(INTERNAL_TOKEN);
                return properties;
            });

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    // ---------- §4.1 ingest ----------

    @Test
    @DisplayName("ingest：§4.1 的 12 个字段一个不多一个不少，traceId 同时进 body 和头")
    void ingestSendsEveryContractField() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.json("{\"accepted\":true,\"taskId\":\"task-1\"}"))) {
            contextFor(stub).run(context -> {
                assertThat(context.getStartupFailure()).as("装配不该失败").isNull();
                MDC.put(TraceId.MDC_KEY, "trace-ingest-01");

                AiIngestResp response = context.getBean(AiClient.class).ingest(fullIngestRequest());

                assertThat(response.getAccepted()).isTrue();
                assertThat(response.getTaskId()).isEqualTo("task-1");

                StubHttpServer.Request sent = stub.lastRequest();
                assertThat(sent.method()).isEqualTo("POST");
                assertThat(sent.path()).isEqualTo("/ai/ingest");
                assertThat(sent.header("X-Internal-Token")).isEqualTo(INTERNAL_TOKEN);
                assertThat(sent.header(TraceId.HEADER))
                        .as("出站没带 X-Trace-Id，Python 侧的日志就对不上号")
                        .isEqualTo("trace-ingest-01");

                Map<String, Object> body = readJson(sent);
                assertThat(body).as("少一个字段 Python 不会报错，只会安静地少做一件事")
                        .containsOnlyKeys("docId", "kbId", "fileUrl", "fileType", "docTitle",
                                "deptId", "aclDeptIds", "chunkSize", "chunkOverlap",
                                "indexVersion", "callbackUrl", "traceId");
                assertThat(body.get("docId")).isEqualTo("1847362905999999999");
                assertThat(body.get("fileType")).isEqualTo("pdf");
                assertThat(body.get("deptId")).as("权限过滤字段，缺了检索层的部门过滤会形同虚设")
                        .isEqualTo("1001");
                assertThat(body.get("aclDeptIds")).isEqualTo(List.of("1001", "1002"));
                assertThat(body.get("chunkSize")).isEqualTo(800);
                assertThat(body.get("indexVersion")).isEqualTo(2);
                assertThat(body.get("callbackUrl")).isEqualTo("/internal/ai/callback/ingest");
                assertThat(body.get("traceId")).isEqualTo("trace-ingest-01");
            });
        }
    }

    // ---------- §4.2 retrieve ----------

    @Test
    @DisplayName("retrieve：请求带 deptIds，响应能解析出 segments 与 costMs")
    void retrieveParsesSegments() throws IOException {
        String responseBody = """
                {
                  "segments": [
                    {"segmentId": "seg_00031", "docId": "1847362905999999999",
                     "docTitle": "员工手册2026.pdf", "headingPath": "第三章 考勤 > 3.2 年假",
                     "pageNo": 18, "content": "年假按工龄计算", "score": 0.83,
                     "vectorScore": 0.79, "bm25Score": 0.5, "rerankScore": 0.91}
                  ],
                  "costMs": 37
                }
                """;
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.json(responseBody))) {
            contextFor(stub).run(context -> {
                AiRetrieveResp response = context.getBean(AiClient.class).retrieve(retrieveRequest());

                assertThat(response.getCostMs()).isEqualTo(37L);
                assertThat(response.getSegments()).hasSize(1);
                assertThat(response.getSegments().get(0).getSegmentId()).isEqualTo("seg_00031");
                assertThat(response.getSegments().get(0).getPageNo()).isEqualTo(18);
                assertThat(response.getSegments().get(0).getScore()).isEqualTo(0.83);
                assertThat(response.getSegments().get(0).getRerankScore()).isEqualTo(0.91);

                assertThat(stub.lastRequest().header("X-Internal-Token")).isEqualTo(INTERNAL_TOKEN);
                Map<String, Object> body = readJson(stub.lastRequest());
                assertThat(body.get("question")).isEqualTo("年假怎么计算？");
                assertThat(body.get("deptIds")).as("文档 §4.2：权限过滤就靠它，不能是空集合")
                        .isEqualTo(List.of("1001"));
                assertThat(body.get("retrievalMode")).isEqualTo("hybrid");
            });
        }
    }

    // ---------- §4.4 错误映射 ----------

    @Test
    @DisplayName("读超时 → 40001，且**不重试**（请求已被受理，重发会造成重复投递）")
    void readTimeoutBecomes40001WithoutRetry() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.json("{}").delayed(900L))) {
            contextFor(stub, "kb.ai.read-timeout=200ms").run(context -> {
                BizException failure = catchThrowableOfType(
                        () -> context.getBean(AiClient.class).retrieve(retrieveRequest()),
                        BizException.class);

                assertThat(failure.getResultCode()).isEqualTo(ResultCode.AI_TIMEOUT);
                assertThat(failure.getResultCode().getCode()).isEqualTo(40001);
                assertThat(failure.getMessage()).as("给用户看的是文档 §1.4 的中文文案，不带技术细节")
                        .isEqualTo(ResultCode.AI_TIMEOUT.getMessage());
                assertThat(stub.requestCount())
                        .as("重试了！读超时意味着 Python 已经收下请求正在算，重发会让同一份文档被投递两次")
                        .isEqualTo(1);
            });
        }
    }

    @Test
    @DisplayName("对方答了 500 → 40002，同样不重试（重试还是同一个结果）")
    void serverErrorBecomes40002WithoutRetry() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> new StubHttpServer.Answer(500, "application/json", "{\"detail\":\"boom\"}", 0L))) {
            contextFor(stub).run(context -> {
                BizException failure = catchThrowableOfType(
                        () -> context.getBean(AiClient.class).ingest(fullIngestRequest()),
                        BizException.class);

                assertThat(failure.getResultCode()).isEqualTo(ResultCode.AI_UNAVAILABLE);
                assertThat(failure.getResultCode().getCode()).isEqualTo(40002);
                assertThat(stub.requestCount()).as("对方已经答了，重试只会让它再算一遍").isEqualTo(1);
            });
        }
    }

    @Test
    @DisplayName("连接期失败 → 重试一次后 40002（用真实 TCP 连接数证明『一次』）")
    void connectFailureIsRetriedExactlyOnce() throws IOException {
        try (AcceptAndCloseServer server = AcceptAndCloseServer.start()) {
            contextFor(server.baseUrl()).run(context -> {
                BizException failure = catchThrowableOfType(
                        () -> context.getBean(AiClient.class).retrieve(retrieveRequest()),
                        BizException.class);

                assertThat(failure.getResultCode()).isEqualTo(ResultCode.AI_UNAVAILABLE);
                assertThat(server.acceptedCount())
                        .as("kb.ai.max-attempts=2 → 连接期失败应当重试一次，总共两次连接")
                        .isEqualTo(2);
            });
        }
    }

    @Test
    @DisplayName("端口上没人监听 → 也是 40002，不是 99999")
    void connectionRefusedBecomes40002() throws IOException {
        int freePort;
        try (ServerSocket probe = new ServerSocket(0)) {
            freePort = probe.getLocalPort();
        }
        contextFor("http://127.0.0.1:" + freePort).run(context -> {
            BizException failure = catchThrowableOfType(
                    () -> context.getBean(AiClient.class).retrieve(retrieveRequest()),
                    BizException.class);

            assertThat(failure.getResultCode()).isEqualTo(ResultCode.AI_UNAVAILABLE);
        });
    }

    // ---------- §3.5.11 POST/GET /ai/segment ----------

    @Test
    @DisplayName("segment：GET 到 /ai/segment/{id}，携带内部密钥，按 AiSegment 反序列化")
    void segmentGetsByPathAndParsesLocators() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(request -> StubHttpServer.Answer.json(
                "{\"segmentId\":\"1847362905999999999-2-7\","
                        + "\"docId\":\"1847362905999999999\","
                        + "\"docTitle\":\"员工手册\","
                        + "\"content\":\"年假按工龄计算。\","
                        + "\"headingPath\":\"员工手册 > 第三章 考勤 > 3.2 年假\","
                        + "\"pageNo\":18}"))) {
            contextFor(stub).run(context -> {
                assertThat(context.getStartupFailure()).as("装配不该失败").isNull();
                MDC.put(TraceId.MDC_KEY, "trace-seg-01");

                AiSegment response = context.getBean(AiClient.class)
                        .segment("1847362905999999999-2-7");

                // 字段名写错一个字母**不会报错**，只会静默得到 null ——
                // 引用卡片上的页码和标题路径直接消失，且没有任何异常。所以逐个断言。
                assertThat(response.getSegmentId()).isEqualTo("1847362905999999999-2-7");
                assertThat(response.getDocId()).isEqualTo("1847362905999999999");
                assertThat(response.getContent()).isEqualTo("年假按工龄计算。");
                assertThat(response.getHeadingPath()).isEqualTo("员工手册 > 第三章 考勤 > 3.2 年假");
                assertThat(response.getPageNo()).isEqualTo(18);

                StubHttpServer.Request sent = stub.lastRequest();
                assertThat(sent.method()).isEqualTo("GET");
                assertThat(sent.path()).isEqualTo("/ai/segment/1847362905999999999-2-7");
                assertThat(sent.header(TraceId.HEADER)).isEqualTo("trace-seg-01");
                assertThat(sent.header("X-Internal-Token")).isEqualTo(INTERNAL_TOKEN);
            });
        }
    }

    @Test
    @DisplayName("segment：kb-ai 回 404 → 10004（不是 40002）——「引用过期」和「服务挂了」是两回事")
    void segmentNotFoundBecomesNotFoundNotUnavailable() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(request -> StubHttpServer.Answer.status(404))) {
            contextFor(stub).run(context -> {
                assertThat(context.getStartupFailure()).as("装配不该失败").isNull();
                AiClient client = context.getBean(AiClient.class);

                BizException failure = catchThrowableOfType(
                        () -> client.segment("1847362905999999999-1-0"), BizException.class);

                assertThat(failure).as("必须抛 BizException，而不是裸的 RestClientResponseException").isNotNull();
                assertThat(failure.getResultCode())
                        .as("报 40002 会把排查的人引到「kb-ai 是不是挂了」，而真相是这条引用过期了")
                        .isEqualTo(ResultCode.NOT_FOUND);
            });
        }
    }

    // ---------- §4.6 purge ----------

    @Test
    @DisplayName("purge：路径 /ai/purge、带上 X-Internal-Token、docIds 原样发出、两个计数能解析")
    void purgeSendsInternalTokenAndParsesCounts() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.json("{\"deletedChunks\":37,\"matchedDocs\":2}"))) {
            contextFor(stub).run(context -> {
                assertThat(context.getStartupFailure()).as("装配不该失败").isNull();
                MDC.put(TraceId.MDC_KEY, "trace-purge-01");

                AiPurgeResp response = context.getBean(AiClient.class).purge(purgeRequest());

                assertThat(response.getDeletedChunks()).isEqualTo(37);
                assertThat(response.getMatchedDocs()).isEqualTo(2);

                StubHttpServer.Request sent = stub.lastRequest();
                assertThat(sent.method()).isEqualTo("POST");
                assertThat(sent.path()).isEqualTo("/ai/purge");
                // 这一条是整个接口能不能通的唯一前提：kb-ai 的 /ai/purge 只认这个头，
                // 漏了就是 401，而 Java 侧会把它收敛成 40002（「知识库服务暂不可用」），
                // 看起来像 Python 挂了 —— 排查方向从第一秒就是错的。
                assertThat(sent.header("X-Internal-Token"))
                        .as("没带 X-Internal-Token，kb-ai 会 401，而日志里只看到 40002")
                        .isEqualTo(INTERNAL_TOKEN);
                assertThat(sent.header(TraceId.HEADER)).isEqualTo("trace-purge-01");

                Map<String, Object> body = readJson(sent);
                assertThat(body).containsOnlyKeys("kbId", "docIds");
                assertThat(body.get("kbId")).isEqualTo("1847000000000000001");
                assertThat(body.get("docIds"))
                        .isEqualTo(List.of("1847362905999999999", "1847362905999999998"));
            });
        }
    }

    @Test
    @DisplayName("purge 整库：docIds 保持 null，绝不发成空数组（空数组在 kb-ai 侧 = 一行都不删）")
    void purgeWholeKbKeepsDocIdsNull() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.json("{\"deletedChunks\":0,\"matchedDocs\":0}"))) {
            contextFor(stub).run(context -> {
                AiPurgeReq request = new AiPurgeReq();
                request.setKbId("1847000000000000001");
                // 故意不设 docIds —— 契约里"清整库"就是这么表达的

                context.getBean(AiClient.class).purge(request);

                assertThat(stub.lastRequest().header("X-Internal-Token")).isEqualTo(INTERNAL_TOKEN);
                Map<String, Object> body = readJson(stub.lastRequest());
                // null 与"字段整个不出现"对 kb-ai 是同一个意思（pydantic 里都是 None），
                // 两种都接受；**钉的是"不是空数组"**。发成 [] 的话删库会变成静默不删：
                // 接口 200、返回 0/0、日志里一句"已清 0 个切片"，而库里的切片一个没少。
                assertThat(body.get("docIds"))
                        .as("docIds 发成空数组会让删库静默失效")
                        .isNull();
            });
        }
    }

    // ---------- §4.3 chat（SSE 透传） ----------

    @Test
    @DisplayName("chat：SSE 逐字透传，Accept 声明 text/event-stream，stream 被强制成 true")
    void chatRelaysSseVerbatim() throws IOException {
        String stream = """
                event: start
                data: {"sessionId":"1848100000000000001","messageId":"1848100000000000009"}

                event: delta
                data: {"text":"按员工手册"}

                event: done
                data: {"messageId":"1848100000000000009","latencyMs":2410,"rejected":false}

                """;
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.sse(stream))) {
            contextFor(stub).run(context -> {
                MDC.put(TraceId.MDC_KEY, "trace-chat-01");

                AiChatReq request = new AiChatReq();
                request.setQuestion("年假怎么计算？");
                request.setStream(Boolean.FALSE); // 故意传 false，验证 AiClient 会纠正它

                ByteArrayOutputStream sink = new ByteArrayOutputStream();
                context.getBean(AiClient.class).chat(request, AiCredential.none(), sink);

                assertThat(sink.toString(StandardCharsets.UTF_8))
                        .as("Java 只搬字节，不解析事件 —— 一旦重新拼装就会引入第二套事件口径")
                        .isEqualTo(stream);
                assertThat(stub.lastRequest().path()).isEqualTo("/ai/chat");
                assertThat(stub.lastRequest().header("X-Internal-Token")).isEqualTo(INTERNAL_TOKEN);
                assertThat(stub.lastRequest().header("Accept")).contains("text/event-stream");
                assertThat(stub.lastRequest().header(TraceId.HEADER)).isEqualTo("trace-chat-01");
                assertThat(readJson(stub.lastRequest()).get("stream"))
                        .as("文档 §4.3 的请求体里写的就是 stream=true，Java 侧没有非流式分支")
                        .isEqualTo(Boolean.TRUE);
            });
        }
    }

    @Test
    @DisplayName("★ chat 把每用户凭据挂到三个 X-Ai-* 头上（待定项 ⑬ 方案 A 的落点）")
    void chatForwardsUserCredentialInHeaders() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.sse("event: done\ndata: {}\n\n"))) {
            contextFor(stub).run(context -> {
                AiChatReq request = new AiChatReq();
                request.setQuestion("年假怎么计算？");

                context.getBean(AiClient.class).chat(request,
                        AiCredential.of("sk-forward-me-1234", "https://api.example.com/v1", "gpt-4o-mini"),
                        new ByteArrayOutputStream());

                // 三个头名与 kb-ai/app/llm/credentials.py 的常量一一对应。**写错不会报任何错** ——
                // 只会安静地退化成"用户没配 Key"，然后 503，排查方向会偏到"他是不是真没配"。
                // 所以这条断言是跨语言契约的一部分，不是"顺手测一下头"。
                assertThat(stub.lastRequest().header(AiCredential.HEADER_API_KEY))
                        .isEqualTo("sk-forward-me-1234");
                assertThat(stub.lastRequest().header(AiCredential.HEADER_BASE_URL))
                        .isEqualTo("https://api.example.com/v1");
                assertThat(stub.lastRequest().header(AiCredential.HEADER_MODEL))
                        .isEqualTo("gpt-4o-mini");

                // Key 只能走头。请求体会被完整记进排查日志（ChatSseTee 就是这么干的），
                // 一旦它也在 body 里，这份日志就成了凭据泄漏现场
                assertThat(stub.lastRequest().body())
                        .as("明文 Key 不许出现在请求体里")
                        .doesNotContain("sk-forward-me-1234");
            });
        }
    }

    @Test
    @DisplayName("没有凭据 → 三个 X-Ai-* 头一个都不发（不是发空值）")
    void noCredentialSendsNoAiHeaders() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.sse("event: done\ndata: {}\n\n"))) {
            contextFor(stub).run(context -> {
                AiChatReq request = new AiChatReq();
                request.setQuestion("年假怎么计算？");

                context.getBean(AiClient.class).chat(request, AiCredential.none(), new ByteArrayOutputStream());

                // 发三个空头在 kb-ai 那边会走同一个分支（`from_headers` 判成"没收到"），
                // 但中间任何一层代理/日志采集都会记一笔 —— 而"用户没配"这件事不需要被记录
                assertThat(stub.lastRequest().header(AiCredential.HEADER_API_KEY)).isNull();
                assertThat(stub.lastRequest().header(AiCredential.HEADER_BASE_URL)).isNull();
                assertThat(stub.lastRequest().header(AiCredential.HEADER_MODEL)).isNull();
            });
        }
    }

    @Test
    @DisplayName("chat：Python 返回错误状态 → 40002，且不重试")
    void chatErrorStatusBecomes40002() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> new StubHttpServer.Answer(503, "text/plain", "unavailable", 0L))) {
            contextFor(stub).run(context -> {
                AiChatReq request = new AiChatReq();
                request.setQuestion("年假怎么计算？");

                BizException failure = catchThrowableOfType(
                        () -> context.getBean(AiClient.class)
                                .chat(request, AiCredential.none(), new ByteArrayOutputStream()),
                        BizException.class);

                assertThat(failure.getResultCode()).isEqualTo(ResultCode.AI_UNAVAILABLE);
                assertThat(stub.requestCount())
                        .as("一旦开始写响应体就没法回退，SSE 不做自动重试")
                        .isEqualTo(1);
            });
        }
    }

    @Test
    @DisplayName("chat：等不到响应头 → 40001（用的是 chat-read-timeout，不是 read-timeout）")
    void chatTimeoutUsesChatReadTimeout() throws IOException {
        try (StubHttpServer stub = StubHttpServer.start(
                request -> StubHttpServer.Answer.sse("event: done\ndata: {}\n\n").delayed(900L))) {
            contextFor(stub, "kb.ai.read-timeout=5s", "kb.ai.chat-read-timeout=200ms").run(context -> {
                AiChatReq request = new AiChatReq();
                request.setQuestion("年假怎么计算？");

                BizException failure = catchThrowableOfType(
                        () -> context.getBean(AiClient.class)
                                .chat(request, AiCredential.none(), new ByteArrayOutputStream()),
                        BizException.class);

                assertThat(failure.getResultCode())
                        .as("如果 chat 误用了普通的 60s 客户端，这里会等满 5 秒才超时")
                        .isEqualTo(ResultCode.AI_TIMEOUT);
            });
        }
    }

    // ---------- helpers ----------

    private ApplicationContextRunner contextFor(StubHttpServer stub, String... extraProperties) {
        return contextFor(stub.baseUrl(), extraProperties);
    }

    private ApplicationContextRunner contextFor(String baseUrl, String... extraProperties) {
        List<String> properties = new ArrayList<>(List.of(
                "kb.ai.base-url=" + baseUrl,
                "kb.ai.connect-timeout=2s",
                "kb.ai.read-timeout=3s",
                "kb.ai.chat-read-timeout=3s",
                "kb.ai.max-attempts=2"));
        properties.addAll(List.of(extraProperties));
        return runner.withPropertyValues(properties.toArray(String[]::new));
    }

    /**
     * 把桩收到的请求体当成 JSON 读出来，按<b>字段名</b>断言。
     *
     * <p>为什么不直接对原始字符串做 {@code contains}：那种断言很容易变成空转
     * （值里凑巧出现的字符也能让它变绿），而且"多发了一个字段"这类错误它永远发现不了。
     * 读成 Map 之后 {@code containsOnlyKeys} 能同时钉住"字段名对不对"和"有没有多/少"。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readJson(StubHttpServer.Request request) {
        // Jackson 3 的 readValue(String, Class) 只能给出原始 Map（泛型在运行时不存在），
        // 所以这里必然有一次未检查转换。断言侧只做读取，类型是安全的。
        return JSON.readValue(request.body(), Map.class);
    }

    private static AiIngestReq fullIngestRequest() {
        AiIngestReq request = new AiIngestReq();
        request.setDocId("1847362905999999999");
        request.setKbId("1847000000000000001");
        request.setFileUrl("http://127.0.0.1:9000/kb/1847/员工手册2026.pdf?X-Amz-Signature=abc");
        request.setFileType("pdf");
        request.setDocTitle("员工手册2026.pdf");
        request.setDeptId("1001");
        request.setAclDeptIds(List.of("1001", "1002"));
        request.setChunkSize(800);
        request.setChunkOverlap(100);
        request.setIndexVersion(2);
        request.setCallbackUrl("/internal/ai/callback/ingest");
        return request;
    }

    private static AiRetrieveReq retrieveRequest() {
        AiRetrieveReq request = new AiRetrieveReq();
        request.setQuestion("年假怎么计算？");
        request.setDeptIds(List.of("1001"));
        request.setKbIds(List.of("1847000000000000001"));
        request.setTopK(5);
        request.setRetrievalMode("hybrid");
        request.setEnableRerank(true);
        return request;
    }

    private static AiPurgeReq purgeRequest() {
        AiPurgeReq request = new AiPurgeReq();
        request.setKbId("1847000000000000001");
        request.setDocIds(List.of("1847362905999999999", "1847362905999999998"));
        return request;
    }

    /**
     * 一个"接受连接后立刻关掉"的服务器：用来制造可重试的失败，
     * 并<b>数出客户端到底尝试了几次</b>。
     *
     * <p>为什么需要一个专门数连接数的替身：{@link StubHttpServer} 只能数"收到了几次请求"，
     * 而连接期失败时请求根本没被完整处理，桩上不会有记录。要证明"重试了<b>一次</b>"
     * （而不是零次或两次），唯一可靠的办法就是数 TCP 连接。
     */
    private static final class AcceptAndCloseServer implements AutoCloseable {

        private final ServerSocket serverSocket;
        private final AtomicInteger accepted = new AtomicInteger();

        private AcceptAndCloseServer(ServerSocket serverSocket) {
            this.serverSocket = serverSocket;
            Thread thread = new Thread(() -> {
                while (!serverSocket.isClosed()) {
                    try (Socket socket = serverSocket.accept()) {
                        // 立刻关闭：客户端会拿到 reset / EOF，属于"连接期失败"
                        accepted.incrementAndGet();
                    } catch (IOException e) {
                        return;
                    }
                }
            }, "accept-and-close");
            thread.setDaemon(true);
            thread.start();
        }

        static AcceptAndCloseServer start() throws IOException {
            return new AcceptAndCloseServer(new ServerSocket(0, 8, InetAddress.getLoopbackAddress()));
        }

        String baseUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort();
        }

        int acceptedCount() {
            return accepted.get();
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
        }
    }
}
