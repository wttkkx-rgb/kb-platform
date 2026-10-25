package com.itwangkai.kb.modules.doc.controller;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.doc.dto.DocChunkVO;
import com.itwangkai.kb.modules.doc.dto.DocDetailVO;
import com.itwangkai.kb.modules.doc.dto.DocDownload;
import com.itwangkai.kb.modules.doc.dto.DocPreviewVO;
import com.itwangkai.kb.modules.doc.dto.DocQuery;
import com.itwangkai.kb.modules.doc.dto.DocSegmentVO;
import com.itwangkai.kb.modules.doc.dto.DocStatusSnapshot;
import com.itwangkai.kb.modules.doc.dto.DocStatusVO;
import com.itwangkai.kb.modules.doc.dto.DocUploadCompleteForm;
import com.itwangkai.kb.modules.doc.dto.DocUploadCompleteVO;
import com.itwangkai.kb.modules.doc.dto.DocUploadForm;
import com.itwangkai.kb.modules.doc.dto.DocUploadInitForm;
import com.itwangkai.kb.modules.doc.dto.DocUploadInitVO;
import com.itwangkai.kb.modules.doc.dto.DocUploadVO;
import com.itwangkai.kb.modules.doc.dto.DocVO;
import com.itwangkai.kb.modules.doc.dto.ReindexVO;
import com.itwangkai.kb.modules.doc.service.DocService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 文档接口（文档 §3.5.1 ~ §3.5.11，十一个全在）。
 *
 * <p><b>类上没有 {@code @PreAuthorize}</b>，与 {@code KbController} 同样的理由：
 * 这几个接口只要求"已登录"，再往下是<b>按库</b>判权限（读要 READ、写要 WRITE），
 * 不是按角色。写成注解就会出现两套权限来源。
 *
 * <p><b>§3.5.2~3.5.4（分片上传）2026-10-20 补上了</b>：之前一直标着"需要对象存储的
 * 多段上传能力，本地磁盘实现没有这个概念"。这个判断是错的 —— 分片上传要的不是
 * "对象存储的分片 API"，而是"<b>把半成品放哪、怎么知道收过哪几片</b>"，
 * 一个目录加一个会话文件就够了（`infra/storage/UploadStaging`）。
 * 真正需要对象存储多段支持时才换实现，接口形状不变。
 *
 * <p><b>§3.5.11（切片原文）2026-10-19 补上了</b>：kb-ai 有了 {@code GET /ai/segment}，
 * 而 Java 侧改为直连它取正文+页码+标题路径（{@code kb_doc_segment} 那张表删掉之后，
 * Java 手里已经没有这些数据了 —— 也没必要再存一份）。
 *
 * <p><b>§3.5.1 收窄了一处，必须知道</b>：契约的后缀白名单里写了 {@code .doc}，
 * 但 kb-ai 只能解析 {@code docx}（Word 97-2003 的二进制格式它读不了）。
 * 收下 {@code .doc} 的结果是"上传成功、解析必失败"，所以这里明确拒绝并提示另存为
 * {@code .docx}。判定与文案在 {@code DocServiceImpl#resolveFileType}。
 */
@Slf4j
@RestController
@RequestMapping("/api/doc")
@RequiredArgsConstructor
public class DocController {

    private final DocService docService;

    /**
     * 上传文档（§3.5.1）。需目标库 WRITE 权限。
     *
     * <p>返回 {@code PENDING} 后前端<b>必须改用</b>
     * {@code GET /api/doc/{id}/status} 轮询，不要拿这个响应当作"解析完了"。
     *
     * <p><b>失败路径都不留半成品</b>：后缀/大小/JSON 不合法在写盘前就拒绝；
     * 落库失败会删掉刚写的文件；<b>投递失败会删文件 + 撤回记录</b>并抛 {@code 50002}。
     * 所以前端收到 {@code 50002} 时正确的动作是"提示重传"，而不是"去列表里找那条记录" ——
     * 它已经被撤回了。理由见 {@code DocServiceImpl#upload}。
     *
     * <p>表单字段用 {@code @RequestParam} 一个个接，不直接绑到 record 上：
     * multipart 里混着 {@code MultipartFile} 和文本，绑 record 走的构造器参数名匹配
     * 依赖编译期保留参数名，而"能不能跑取决于编译器开关"的事不该出现在这里。
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<DocUploadVO> upload(@RequestParam("kbId") String kbId,
                                      @RequestParam("file") MultipartFile file,
                                      @RequestParam(value = "title", required = false) String title,
                                      @RequestParam(value = "tags", required = false) String tags,
                                      @RequestParam(value = "extraMeta", required = false) String extraMeta,
                                      @RequestParam(value = "allowDuplicate", required = false) boolean allowDuplicate) {
        return Result.ok(docService.upload(
                new DocUploadForm(kbId, file, title, tags, extraMeta, allowDuplicate)));
    }

    /**
     * 初始化分片上传（§3.5.2）。需目标库 {@code WRITE} 权限。
     *
     * <p><b>它只建会话，不占资源</b>：不写库、不写对象存储，只在暂存区留一个目录。
     * 所以"init 之后不传了"的唯一后果是一个过期目录，由下一次 init 顺手清掉。
     *
     * <p>返回的 {@code uploadId} 要一直带到 {@code chunk} 与 {@code complete}。
     * <b>它绑定发起人</b>：换个人拿同一个 uploadId 塞分片会被 {@code 10003} 拒掉
     * （合并出来的文档归属建会话的那个人，不能让别人的字节混进去）。
     */
    @PostMapping("/upload/init")
    public Result<DocUploadInitVO> initUpload(@RequestBody DocUploadInitForm form) {
        return Result.ok(docService.initUpload(form));
    }

    /**
     * 上传一个分片（§3.5.3）。需目标库 {@code WRITE} 权限（在 init 与 complete 时判定）。
     *
     * <p><b>请求体是裸字节，不是 multipart、也不是 JSON</b> —— 所以下面用
     * {@code request.getInputStream()} 而不是 {@code @RequestBody byte[]}：
     * 后者会把一整片（默认 5MB，最大 50MB）读进堆内存，并发几个上传就是几百 MB。
     * 流式读的代价只有一个：字节数要自己校验（{@code Content-Length} 在这一层最可信，
     * 而"实际读到的字节数"由 Service 在写盘时数）。
     *
     * <p><b>重复上传同一 {@code partNumber} = 覆盖</b>，所以断点续传的客户端不需要
     * 先问"这片收过没有"—— 无脑重传是幂等的。
     */
    @PutMapping(value = "/upload/{uploadId}/chunk", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public Result<DocChunkVO> uploadChunk(@PathVariable String uploadId,
                                          @RequestParam("partNumber") int partNumber,
                                          HttpServletRequest request) throws IOException {
        long declared = request.getContentLengthLong();
        return Result.ok(docService.uploadChunk(uploadId, partNumber, declared, request.getInputStream()));
    }

    /**
     * 合并分片并创建文档（§3.5.4）。需目标库 {@code WRITE} 权限（**会重新判一次**：
     * 会话可能建在一天前，这期间授权可能被撤、库可能被删）。
     *
     * <p>成功之后与直传完全一致：拿 {@code docId} 去轮询 {@code /status}。
     * <b>{@code PENDING} 只代表投递成功，不代表解析完了。</b>
     *
     * <p>请求体允许为空（{@code required = false}）：为空就用 init 时登记的那个 MD5。
     * 契约里它是必填，但服务端已经有这个值 —— 强制必填只会让手写的调试请求
     * 因为"少一个字段"被拒，那不是在校验，是在为难调用方。
     */
    @PostMapping("/upload/{uploadId}/complete")
    public Result<DocUploadCompleteVO> completeUpload(
            @PathVariable String uploadId,
            @RequestBody(required = false) DocUploadCompleteForm form) {
        return Result.ok(docService.completeUpload(
                uploadId,
                form == null ? null : form.getFileMd5(),
                form != null && form.isAllowDuplicate()));
    }

    /**
     * 下载原始文件（§3.5.10）。需所属库 READ 权限。
     *
     * <p><b>与契约原文的差别：直接返回字节流，不是"返回一个预签名 URL"。</b>
     * §3.5.10 写的是后者，但本机没有对象存储 —— 唯一的存储实现是本地磁盘，
     * 给它签一个 {@code file://} 地址是没用的（浏览器会拒绝打开），
     * 所以这里把字节直接流出去。换成 MinIO / OSS 之后本方法会变成
     * "签发 302 到预签名地址"，但<b>接口形状不变</b>，前端不用改。
     *
     * <p><b>为什么手写响应流而不是返回 {@code ResponseEntity<Resource>}</b>：
     * {@code InputStreamResource} 的 {@code contentLength()} 恒为 -1，
     * 而 {@code ResourceHttpMessageConverter} 会用它去设 {@code Content-Length} ——
     * 结果是"长度未知"的下载，浏览器只能显示一个没有进度条的转圈。
     * 手动 {@code setContentLengthLong} 再 {@code transferTo} 是唯一能保证
     * 长度精确的写法，而精确的长度对几十 MB 的文件是必须的。
     *
     * <p><b>异常顺序是刻意的</b>：{@code docService.download(...)} 在设置任何响应头
     * <b>之前</b>调用。所以 10004 / 10003 这类失败发生时响应还没提交，
     * 全局异常处理器能正常写出统一返回体。一旦先设了头再抛异常，
     * 响应就已提交，返回值要么被吞掉、要么变成一个"200 + 空文件"。
     */
    @GetMapping("/{id}/download")
    public void download(@PathVariable String id, HttpServletResponse response) throws IOException {
        DocDownload file = docService.download(IdUtils.parseLong(id, "文档 ID"));

        response.setContentType(file.contentType());
        response.setContentLengthLong(file.size());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(file.fileName()));

        try (InputStream content = file.content()) {
            content.transferTo(response.getOutputStream());
        } catch (IOException e) {
            // 走到这里的绝大多数情况是**客户端中途断开**（用户取消下载、关掉标签页、
            // 或者网络断了）。这不值得记 ERROR —— 那会让真正的问题淹没在噪音里。
            // 但也不能完全静默：连的是本机磁盘还是对象存储，出问题的排查方向完全不同。
            log.debug("下载中断 docId={}：{}", id, e.getMessage());
            throw e;
        }
    }

    /**
     * 在线预览（§3.5.12，2026-10-25 新增）。需所属库 READ 权限。
     *
     * <p>返回的是**可读的文本**（txt / md / docx 已抽正文），不是字节流 ——
     * 只有 PDF 回一个 {@code mode=pdf} 标记，由前端用下载接口的字节交给浏览器渲染。
     * 这样同一个接口能同时服务"纯文本直接显示"和"PDF 保真显示"，
     * 而权限判定仍然只有一条（{@code DocServiceImpl#requireRead}）。
     *
     * <p><b>失败语义</b>：文档不存在 / 没有原始文件 → 10004；无库权限 → 10003；
     * 读盘或解包失败 → 50001。前端拿到后应该给"下载查看"的兜底，而不是空白弹窗。
     */
    @GetMapping("/{id}/preview")
    public Result<DocPreviewVO> preview(@PathVariable String id) {
        return Result.ok(docService.preview(IdUtils.parseLong(id, "文档 ID")));
    }

    /** 文档列表（§3.5.5）。只返回当前用户有权访问的知识库下的文档 */
    @GetMapping
    public Result<PageResult<DocVO>> page(@Valid DocQuery query) {
        return Result.ok(docService.page(query));
    }

    /** 文档详情（§3.5.6）。需所属库 READ 权限；<b>不下发 {@code ossKey}</b> */
    @GetMapping("/{id}")
    public Result<DocDetailVO> detail(@PathVariable String id) {
        return Result.ok(docService.detail(IdUtils.parseLong(id, "文档 ID")));
    }

    /**
     * 解析/向量化状态（§3.5.7）。需所属库 READ 权限。前端建议 2 秒一次，
     * 拿到 {@code finished = true} 后停止。
     *
     * <p><b>为什么这个方法返回 {@code ResponseEntity} 而不是 {@code Result}</b>：
     * 它多了一个 304 分支，而 304 <b>按 HTTP 规范不能带响应体</b> ——
     * 统一返回体在这里必须让路，否则就成了"304 还带 JSON"的非法响应。
     * 业务失败（10004 / 10003）仍然是正常的统一返回体，因为那条路径是抛异常出去的，
     * 根本不经过这里。
     *
     * <p><b>⚠️ 前端不要自己往这个请求上挂 {@code If-None-Match}。</b>
     * 304 落在 axios 的 {@code validateStatus}（默认只认 2xx）之外，会被当成错误弹提示。
     * 正确做法是**什么都不做**：把 {@code ETag} 交给浏览器，浏览器的 HTTP 缓存
     * 会自动带上条件请求、并在命中 304 时透明地把缓存的 200 交给 JS。
     * 带宽一样省下来了，而 JS 永远看不到 304。
     * 服务端之所以还是实现 304，是因为"命中条件返回 304"是协议要求 ——
     * 任何走 HTTP 缓存的客户端（浏览器、代理、curl）都依赖它。
     *
     * <p>响应带 {@code Cache-Control: no-cache}：不是"不缓存"，而是
     * "每次使用前必须回来校验"。这正是 ETag 想表达的语义。
     */
    @GetMapping("/{id}/status")
    public ResponseEntity<Result<DocStatusVO>> status(
            @PathVariable String id,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {

        DocStatusSnapshot snapshot = docService.status(IdUtils.parseLong(id, "文档 ID"));

        if (etagMatches(ifNoneMatch, snapshot.etag())) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, snapshot.etag())
                    .build();
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, snapshot.etag())
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .body(Result.ok(snapshot.status()));
    }

    /**
     * 删除文档（§3.5.8）。需所属库 WRITE 权限。
     *
     * <p>文档处于 {@code PENDING / PARSING / EMBEDDING} 时返回 {@code 30003}，不删。
     * 没有 force 旁路，理由见 {@code DocServiceImpl#guardNotBusy}。
     * <b>提醒：对象存储文件与 Python 侧向量目前都不会被清理</b>，见该方法的 WARN。
     */
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        docService.delete(IdUtils.parseLong(id, "文档 ID"));
        return Result.ok();
    }

    /**
     * 重建索引 / 重试（§3.5.9）。需所属库 WRITE 权限。
     *
     * <p>文档处于非终态时返回 {@code 30003}（同一 docId 只允许一个进行中的任务）。
     * 2026-10-19 起<b>会真的投递解析任务</b>（V6 给 {@code kb_doc} 补了 {@code dept_id}，
     * 投递需要的那个"文档原来的部门"才有地方取）。投递失败会补偿回重建之前那一版并抛
     * {@code 50002} —— 不会留下一条停在 {@code PENDING} 且没人处理的文档。
     */
    @PostMapping("/{id}/reindex")
    public Result<ReindexVO> reindex(@PathVariable String id) {
        return Result.ok(docService.reindex(IdUtils.parseLong(id, "文档 ID")));
    }

    /**
     * 取单个切片原文（§3.5.11）。需所属库 READ 权限。引用溯源 UI 的支撑接口。
     *
     * <p>{@code segmentId} 的形态是 {@code {docId}-{indexVersion}-{chunkIndex}}
     * （见 kb-ai 的 {@code segment_id_for}），所以它<b>自带 docId</b> ——
     * 服务层拿前缀就能判断"这个 ID 配不配这份文档"，不需要查任何表。
     *
     * <p>失败分三种，别混：{@code 10004} 文档不存在 / {@code 10003} 无权 /
     * {@code 10001} 这个 segmentId 不属于这份文档 / {@code 10004} 切片已失效
     * （重建索引之后旧 ID 就查不到了，这是正常现象）。
     */
    @GetMapping("/{id}/segments/{segmentId}")
    public Result<DocSegmentVO> segment(@PathVariable String id, @PathVariable String segmentId) {
        return Result.ok(docService.segment(IdUtils.parseLong(id, "文档 ID"), segmentId));
    }

    /**
     * 构造 {@code Content-Disposition}（RFC 6266 + RFC 5987）。
     *
     * <p><b>为什么要给两份文件名</b>：
     * <ul>
     *   <li>{@code filename="..."} 是传统字段，按 RFC 2616 只能是 ASCII(ish)，
     *       直接把中文写进去会被某些客户端截断或变成乱码，而且不同浏览器解码方式还不一样
     *       （UTF-8 / GBK 各显神通）；</li>
     *   <li>{@code filename*=UTF-8''...} 是 RFC 5987 的百分号编码字段，现代浏览器都认它，
     *       中文名能原样落地。</li>
     * </ul>
     * 老客户端只认前者，至少能拿到一个"用下划线替换过中文"的名字 —— 不好看，但不是乱码。
     * 只给后者的话，那批客户端会得到空文件名，直接存成 {@code download}。
     *
     * <p><b>{@code +} 必须换回 {@code %20}</b>：{@code URLEncoder} 是按
     * {@code application/x-www-form-urlencoded} 的规则把空格编成 {@code +} 的，
     * 而在 RFC 5987 里 {@code +} 就是一个**字面的加号**。不换的话，
     * 文件名里的空格会在下载后变成 {@code +}，而文件名里本来有 {@code +} 的用户则看不出差别。
     */
    private static String contentDisposition(String fileName) {
        String name = StringUtils.hasText(fileName) ? fileName : "download";
        String ascii = name.replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "_");
        String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    /**
     * {@code If-None-Match} 与本地 ETag 的比对。
     *
     * <p>三件事都不能少，少一件这条判断就会静默失效（永远匹配不上 → 304 分支形同虚设，
     * 或者永远匹配上 → 状态变了也返回 304）：
     * <ol>
     *   <li><b>两边的弱校验前缀 {@code W/} 都要剥掉再比。</b> 我们是弱 ETag（{@code W/"..."}），
     *       而客户端回传时可能带、也可能不带；按字面比字符串就会永远不等。</li>
     *   <li><b>两边的引号都要剥掉。</b> 我们发出去的是 {@code W/"a-b-c"}，
     *       客户端可能回 {@code W/"a-b-c"}，也可能（不规范地）回 {@code W/a-b-c}。</li>
     *   <li><b>{@code *} 单独处理。</b> RFC 9110 规定 {@code If-None-Match: *}
     *       表示"只要资源存在就算命中"，不是"匹配一个字面量为星号的 ETag"。</li>
     * </ol>
     * 头里还可能是一个逗号分隔的列表（多份缓存的校验器），所以逐个比。
     */
    private static boolean etagMatches(String ifNoneMatch, String localEtag) {
        if (!StringUtils.hasText(ifNoneMatch)) {
            return false;
        }
        String header = ifNoneMatch.trim();
        if ("*".equals(header)) {
            return true;
        }
        String local = stripWeakAndQuotes(localEtag);
        for (String candidate : header.split(",")) {
            if (local.equals(stripWeakAndQuotes(candidate))) {
                return true;
            }
        }
        return false;
    }

    /** 剥掉 {@code W/} 前缀与首尾引号，返回可用于内容比较的裸值 */
    private static String stripWeakAndQuotes(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.regionMatches(true, 0, "W/", 0, 2)) {
            value = value.substring(2).trim();
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }
}
