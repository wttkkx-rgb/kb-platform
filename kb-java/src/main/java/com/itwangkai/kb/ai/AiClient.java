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
import com.itwangkai.kb.common.trace.TraceId;
import com.itwangkai.kb.config.RestClientConfig;
import com.itwangkai.kb.config.properties.AiProperties;
import com.itwangkai.kb.config.properties.InternalProperties;
import com.itwangkai.kb.security.InternalTokenFilter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.function.Supplier;

/**
 * Java ↔ Python 的<b>唯一出入口</b>（文档 §5.1 的 {@code ai/} 包，以及 §1.6 的
 * 「前端直连：禁止」—— AI 请求全部经这里转发，鉴权 / 审计 / 限流只有一处）。
 *
 * <p>本类只做四件事：拼路径、发请求、把失败收敛成 {@code BizException}、把 SSE 透传出去。
 * <b>不在这里做权限判断</b>：{@code deptIds} / {@code kbIds} 由调用方（service 层）
 * 先用 {@code KbPermissionService} 算好再传进来。这一步是硬要求 ——
 * 文档 §4.2 禁止"先全量检索再在 Java 侧过滤"，所以传下去的部门集合必须是最终口径。
 *
 * <p>路径写在本类的常量里，{@code baseUrl} 只在配置里出现一次（见 {@link AiProperties}）。
 *
 * <p><b>哪些调用要带每用户凭据</b>（待定项 ⑬ 的定案，方案 A）：只有 {@link #chat}。
 * {@code ingest} 用的是 embedding 模型、{@code retrieve} 压根不碰模型，两者都不需要
 * 用户那把 Key；而 {@code chat} 的 {@link AiCredential} 是<b>必填参数</b> ——
 * 不给默认值、不留两参数重载，就是为了让"忘了代传"在编译期就报错。
 * 这个选择有代价（每条调用点都要显式想一遍"这里要不要带"），换来的是不会出现
 * "编译通过、运行时静默回落到系统级 Key"这种情况 —— 那属于本项目反复踩过的静默失效族。
 */
@Slf4j
@Component
public class AiClient {

    private static final String PATH_INGEST = "/ai/ingest";
    private static final String PATH_RETRIEVE = "/ai/retrieve";
    private static final String PATH_CHAT = "/ai/chat";
    private static final String PATH_PURGE = "/ai/purge";

    /** §3.5.11 的后端：按 segmentId 取一条切片原文。路径参数拼在后面，见 {@link #segment} */
    private static final String PATH_SEGMENT = "/ai/segment";

    /** 日志里用来指代是哪个调用，别用中文（要能在日志里搜） */
    private static final String OP_INGEST = "ingest";
    private static final String OP_RETRIEVE = "retrieve";
    private static final String OP_CHAT = "chat";
    private static final String OP_PURGE = "purge";

    private static final String OP_SEGMENT = "segment";

    /** SSE 一次读这么大的块。2KB 足够放下几条事件，又不至于让首字延迟变差 */
    private static final int RELAY_BUFFER_SIZE = 2048;

    private final RestClient aiRestClient;
    private final RestClient aiSseRestClient;
    private final AiProperties aiProperties;
    private final AiFallbackHandler fallbackHandler;
    private final InternalProperties internalProperties;

    /**
     * 显式写构造器而不是用 {@code @RequiredArgsConstructor}：两个 bean 都是
     * {@code RestClient}，必须靠 {@code @Qualifier} 区分。Lombok 能不能把字段上的
     * {@code @Qualifier} 搬到构造参数上取决于它的 {@code copyableAnnotations} 配置，
     * 这种"要看配置才知道对不对"的事，不如直接写出来 —— 注入错客户端的话，
     * 表现是 chat 用了 60s 超时、长回答被拦腰截断，非常难查。
     */
    public AiClient(@Qualifier(RestClientConfig.NON_STREAMING) RestClient aiRestClient,
                    @Qualifier(RestClientConfig.STREAMING) RestClient aiSseRestClient,
                    AiProperties aiProperties,
                    AiFallbackHandler fallbackHandler,
                    InternalProperties internalProperties) {
        this.aiRestClient = aiRestClient;
        this.aiSseRestClient = aiSseRestClient;
        this.aiProperties = aiProperties;
        this.fallbackHandler = fallbackHandler;
        this.internalProperties = internalProperties;
    }

    /**
     * 投递解析 / 向量化任务（文档 §4.1）。<b>异步受理</b>：返回 {@code accepted} 只代表收下了，
     * 真正的进度靠 Python 回调 {@code /internal/ai/callback/ingest}。
     *
     * <p>调用方要自己保证 {@code fileUrl} 是<b>刚签发的</b>预签名地址（§4.1 明确要求短期有效期），
     * 所以这个方法不适合放进"失败后过一会儿再重投"的重试队列里，除非重签 URL。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 超时 {@code 40001}、不可用 {@code 40002}
     */
    public AiIngestResp ingest(AiIngestReq request) {
        // traceId 同时进 body 和头：文档 §4.1 把它列进了 body 字段表，
        // 而 §1.2 / §4.4 要求走 X-Trace-Id 头。两头都发是刻意的（待定项 ⑦ 定完之前，
        // 少发一个都可能导致 Python 侧取不到值）。
        request.setTraceId(TraceId.current());
        return call(OP_INGEST, () -> aiRestClient.post()
                .uri(PATH_INGEST)
                .header(InternalTokenFilter.HEADER, internalProperties.getToken())
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(AiIngestResp.class));
    }

    /**
     * 只检索不生成（文档 §4.2）。问答（{@link #chat}）内部也走这条，检索调试页直接调它。
     *
     * <p>{@code deptIds} 必须非空且是最终口径 —— 权限过滤在 Python 侧的检索层生效，
     * 传空了等于把全部切片都暴露出去。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 超时 {@code 40001}、不可用 {@code 40002}
     */
    public AiRetrieveResp retrieve(AiRetrieveReq request) {
        return call(OP_RETRIEVE, () -> aiRestClient.post()
                .uri(PATH_RETRIEVE)
                .header(InternalTokenFilter.HEADER, internalProperties.getToken())
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(AiRetrieveResp.class));
    }

    /**
     * 清掉 kb-ai 侧的切片（文档 §4.6）：{@code docIds} 非空 = 删这些文档，{@code null} = 清整个库。
     *
     * <p><b>这个接口补的是"用户以为删干净了、其实没有"</b>：{@code DELETE /api/doc/{id}}
     * 删的是 Java 这边的行和对象文件，kb-ai 的切片在另一个进程、另一个库里，
     * 而检索的候选集是 {@code WHERE kb_id IN (可见库) AND dept_id IN (...)} ——
     * 文档没了、库还在，那批切片就原样留在候选集里，照样能被问答召回。
     *
     * <p><b>幂等，所以可以重试</b>（这一点和 {@link #chat} 相反）：删不到任何行时
     * kb-ai 返回 0/0 + 200，不报 404。于是 {@link #call} 那套"只在连接期失败重试一次"
     * 的判据在这里是安全的 —— 重发最多多删 0 行。
     *
     * <p>所有 AI 出站调用均携带 {@code X-Internal-Token}，密钥复用
     * {@code kb.internal.token}（与 Python 回调 Java 使用的值相同）。
     *
     * <p><b>调用方几乎总是 {@code AiPurgeNotifier}</b>，不是 Service 直接调：
     * 那里统一处理"必须在事务提交之后"和"失败只记日志"这两件事。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 超时 {@code 40001}、不可用 {@code 40002}
     *                                                     （含 401：token 不一致也是这个码，
     *                                                     技术上确实区分不开，但日志里能看到 Python 那句
     *                                                     {@code unauthorized}）
     */
    public AiPurgeResp purge(AiPurgeReq request) {
        return call(OP_PURGE, () -> aiRestClient.post()
                .uri(PATH_PURGE)
                .contentType(MediaType.APPLICATION_JSON)
                // 头名常量取自 Java 侧既有的闸门（InternalTokenFilter.HEADER），
                // 不在这里再写一遍 "X-Internal-Token" —— 两处字面量迟早会有一处写错。
                .header(InternalTokenFilter.HEADER, internalProperties.getToken())
                .body(request)
                .retrieve()
                .body(AiPurgeResp.class));
    }

    /**
     * 按 {@code segmentId} 取一条切片原文（文档 §3.5.11 的后端）。
     *
     * <p><b>为什么需要它</b>：引用溯源点开之后要展示"这段原文出自哪份文档的第几页、
     * 在哪个标题下"。这些数据全在 kb-ai 的 {@code chunk} 表里，Java 侧一个字都没存
     * （{@code kb_doc_segment} 已在 V7 删掉 —— 它从建成起就没有写入方，双写只会不一致）。
     * 所以 {@code GET /api/doc/{id}/segments/{segmentId}} 只能转调这里。
     *
     * <p><b>404 单独翻译成 {@code 10004}，不套 {@code 40002}</b>：
     * 切片不存在是可预期的业务状态（重建索引之后旧 segmentId 就失效了，
     * 而前端的引用卡片本来就允许"点开时已经过期"）。报"知识库服务暂不可用"会把排查的人
     * 引到"kb-ai 是不是挂了"上，而真相是"这条引用过期了"。
     *
     * <p>读取原文同样携带内部密钥；用户的库级 READ 权限由调用方先行检查。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 切片不存在 {@code 10004}、
     *                                                     超时 {@code 40001}、不可用 {@code 40002}
     */
    public AiSegment segment(String segmentId) {
        return call(OP_SEGMENT, () -> aiRestClient.get()
                // 用模板占位而不是字符串拼接：segmentId 会作为**路径段**编码，
                // 里面出现 / 或空格时也不会把路径切歪（雪花号 + 短横线不会，但别依赖这一点）
                .uri(PATH_SEGMENT + "/{segmentId}", segmentId)
                .header(InternalTokenFilter.HEADER, internalProperties.getToken())
                .retrieve()
                .onStatus(status -> status.value() == 404, (request, response) -> {
                    throw new BizException(ResultCode.NOT_FOUND,
                            "该引用已失效（切片可能已随重建索引或删除被清理）");
                })
                .body(AiSegment.class));
    }

    /**
     * RAG 问答（文档 §4.3）：把 Python 的 SSE 流<b>原样</b>透传到 {@code sink}。
     *
     * <p>{@code credential} 是这一轮要代传给 kb-ai 的模型凭据（待定项 ⑬ 方案 A）；
     * 用户没配时传 {@link AiCredential#none()}，此时<b>一个头都不发</b>，
     * 由 kb-ai 回落到它的系统级配置。详见 {@link AiCredential}。
     *
     * <p>调用方通常是 {@code /api/ai/chat} 的 Controller，把 {@code HttpServletResponse}
     * 的输出流传进来（先设好 {@code Content-Type: text/event-stream}）。
     * 本方法只搬字节，不解析事件 —— 事件定义属于 §3.6.5，解析它反而会引入
     * "Java 理解的格式"和"Python 发出的格式"两套口径。
     *
     * <p><b>不自动重试</b>（与 {@code ingest}/{@code retrieve} 不同）：一旦开始往 {@code sink}
     * 写字节，重试就意味着前面已经吐给前端的内容会被重复一次。而"还没写过任何字节"这个窗口
     * 在 SSE 里通常只有几十毫秒，重试的收益抵不上复杂度。
     *
     * <p><b>超时口径</b>：这里用的是 {@code kb.ai.chat-read-timeout}（120s）。
     * 实测（{@code AiClientContractTest}）它约束的是<b>等到 Python 开始响应</b>的时间
     * （JDK 的 request timeout 从发出请求算到收到响应头），不是整条流的硬上限 ——
     * 这正是 SSE 需要的行为：一次回答生成三分钟是正常的，不能被 120s 掐掉。
     * 代价是：如果 Python 在流中途彻底卡死且一个字节都不再发，Java 侧这次调用会一直挂着。
     * 这一条是已知缺口（连接级问题，需要另一套带读超时的流实现），先记在这里。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 超时 {@code 40001}、不可用 {@code 40002}
     */
    public void chat(AiChatReq request, AiCredential credential, OutputStream sink) {
        // 强制 true：本方法是逐字透传，没有"一次性拿完整答案"的分支（文档 §4.3 的字段表也写着 stream=true）
        request.setStream(Boolean.TRUE);
        try {
            aiSseRestClient.post()
                    .uri(PATH_CHAT)
                    .header(InternalTokenFilter.HEADER, internalProperties.getToken())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.TEXT_EVENT_STREAM)
                    // 三个 X-Ai-* 头在这里落地。空凭据 → 一个都不设（理由见 AiCredential 的类注释）
                    .headers(credential::applyTo)
                    .body(request)
                    .exchange((httpRequest, httpResponse) -> {
                        if (httpResponse.getStatusCode().isError()) {
                            // 交给 Spring 把状态码与响应体一起打包成异常，再由下面的统一映射处理
                            throw httpResponse.createException();
                        }
                        relay(httpResponse, sink);
                        return null;
                    });
        } catch (RuntimeException e) {
            throw fallbackHandler.translate(OP_CHAT, e);
        }
    }

    /**
     * 统一的调用入口：按 {@code kb.ai.max-attempts} 重试，并把失败收敛成 {@code BizException}。
     *
     * <p>重试的触发条件很窄（见 {@link AiFallbackHandler#isRetryable}），
     * 这里只负责"按次数循环 + 记日志"，不判断值不值得重试 —— 判据和翻译放在一处，好对齐。
     */
    private <T> T call(String operation, Supplier<T> invocation) {
        int maxAttempts = Math.max(1, aiProperties.getMaxAttempts());
        for (int attempt = 1; ; attempt++) {
            try {
                return invocation.get();
            } catch (RuntimeException cause) {
                if (attempt < maxAttempts && fallbackHandler.isRetryable(cause)) {
                    log.warn("调用 Python 的 {} 第 {} 次失败（{}），按 kb.ai.max-attempts={} 重试",
                            operation, attempt, cause.getClass().getSimpleName(), maxAttempts);
                    continue;
                }
                throw fallbackHandler.translate(operation, cause);
            }
        }
    }

    /**
     * 把响应体逐块搬给调用方。
     *
     * <p><b>每块都要 flush</b>：不刷的话字节会攒在缓冲区里，前端看到的是"卡了很久、然后一大段一次出现"，
     * 流式输出的意义就没了。
     */
    private static void relay(ClientHttpResponse response, OutputStream sink) throws IOException {
        try (InputStream body = response.getBody()) {
            byte[] buffer = new byte[RELAY_BUFFER_SIZE];
            int read;
            while ((read = body.read(buffer)) != -1) {
                sink.write(buffer, 0, read);
                sink.flush();
            }
        }
    }
}
