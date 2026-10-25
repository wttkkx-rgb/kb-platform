package com.itwangkai.kb.modules.doc.service.impl;

import com.itwangkai.kb.ai.AiClient;
import com.itwangkai.kb.ai.AiPurgeNotifier;
import com.itwangkai.kb.ai.dto.AiIngestReq;
import com.itwangkai.kb.ai.dto.AiIngestResp;
import com.itwangkai.kb.ai.dto.AiSegment;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.enums.DocStatus;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.tx.AfterCommit;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.config.properties.StorageProperties;
import com.itwangkai.kb.infra.storage.StorageService;
import com.itwangkai.kb.infra.storage.UploadStaging;
import com.itwangkai.kb.modules.doc.convert.DocConverter;
import com.itwangkai.kb.modules.doc.dto.DocChunkVO;
import com.itwangkai.kb.modules.doc.dto.DocDetailRow;
import com.itwangkai.kb.modules.doc.dto.DocDetailVO;
import com.itwangkai.kb.modules.doc.dto.DocDownload;
import com.itwangkai.kb.modules.doc.dto.DocListRow;
import com.itwangkai.kb.modules.doc.dto.DocPreviewVO;
import com.itwangkai.kb.modules.doc.dto.DocQuery;
import com.itwangkai.kb.modules.doc.dto.DocSegmentVO;
import com.itwangkai.kb.modules.doc.dto.DocStatusRow;
import com.itwangkai.kb.modules.doc.dto.DocStatusSnapshot;
import com.itwangkai.kb.modules.doc.dto.DocStatusVO;
import com.itwangkai.kb.modules.doc.dto.DocUploadCompleteVO;
import com.itwangkai.kb.modules.doc.dto.DocUploadForm;
import com.itwangkai.kb.modules.doc.dto.DocUploadInitForm;
import com.itwangkai.kb.modules.doc.dto.DocUploadInitVO;
import com.itwangkai.kb.modules.doc.dto.DocUploadVO;
import com.itwangkai.kb.modules.doc.dto.DocVO;
import com.itwangkai.kb.modules.doc.dto.ReindexVO;
import com.itwangkai.kb.modules.doc.entity.KbDoc;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
import com.itwangkai.kb.modules.doc.service.DocService;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import com.itwangkai.kb.modules.kb.service.KbService;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import com.itwangkai.kb.modules.user.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 文档元数据服务实现（文档 §3.5.5 ~ §3.5.9）。
 *
 * <p>三个需要知道的前提：
 *
 * <p><b>1. 列表的权限过滤沿用 {@code KbPermissionService#accessibleKbIds}，不在这条 SQL 里重写规则。</b>
 * §5.2 规定可见性判定只有一个入口。如果 {@code KbDocMapper.xml} 里的列表查询自己也写一遍
 * {@code INTERNAL ∪ owner ∪ grant}，就有了第二个入口 —— 以后授权规则一改（比如加"按标签授权"），
 * 漏改一处就会出现"知识库列表里有这个库，但它的文档列表是空的"这类自相矛盾的故障，
 * 而且两边都"看起来对"。代价是可见库的 ID 白名单要传进 SQL，当前规模（几十~几百个库）没问题。
 *
 * <p><b>2. {@code uploadedByName} 走 {@code UserService#idToName}，不 JOIN {@code sys_user}。</b>
 * §5.3 R2：跨模块只走 Service 接口。{@code kb_name} 是另一回事 —— 它来自
 * {@code LEFT JOIN kb_info}，因为那个名字必须在每一行上逐行显示，而"库名"这种只读的
 * 展示字段没有对应的批量 Service 接口（{@code KbService} 没有 idToName 之类的方法）。
 * 这个不对称是有意的，不是忘了：**能走 Service 的走 Service，只为展示用的只读名字才 JOIN**。
 *
 * <p><b>3. 上传与重建索引都会真的投递解析任务（{@code /ai/ingest}）。</b>
 * 重建索引这条<b>直到 2026-10-19 才通</b>：它要沿用文档<b>原来的</b>部门归属，
 * 而那个值当初没有任何一列记着（{@code kb_doc} 没有 {@code dept_id}，
 * {@code kb_doc_segment.dept_id} 也没有写入方，待定项 ①），于是只能"改版本号不投递"，
 * 文档从 {@code FAILED} 变 {@code PENDING} 然后永远停住 —— 比直接失败更糟。
 * V6 给 {@code kb_doc} 补了 {@code dept_id} 之后才真的能重建，代价是
 * <b>V6 之前上传的文档（{@code dept_id IS NULL}）不能重建索引</b>，得重新上传。
 *
 * <p><b>4. 两者都不是事务性操作，靠显式补偿收敛。</b>
 * {@code upload} 失败时删文件 + 逻辑删刚插的那行；{@code reindex} 失败时把文档退回
 * 重建之前那一版。共同的理由是"方法体里有外部 HTTP 调用，不该放在事务里"，
 * 而在这个场景下<b>回滚甚至是有害的</b>（Python 已受理但 Java 回滚 → 回调被判成
 * 版本不存在而丢弃 → 文档卡住）。详见 {@link #reindex} 的方法注释。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocServiceImpl implements DocService {

    /**
     * {@code sortBy} 的白名单。
     *
     * <p><b>必须与 {@code KbDocMapper.xml} 里 {@code ORDER BY} 那段 {@code <choose>} 的
     * {@code <when>} 分支一一对应。</b> 两处分开写是没办法的事（一个是 Java 的入参校验，
     * 一个是 SQL 的列名选择），但"漏了对应上"这件事跑一次就能发现：
     * 传一个没有分支的字段，{@code <otherwise>} 会降级成按上传时间排序 ——
     * {@code DocApiWebTest} 对三个字段各断言了一次排序结果，所以少一个分支就会红。
     * 这也是为什么这里不用 {@code @Pattern}：注解只知道"字符串合法"，
     * 它拦不住"合法但 XML 里没有这个分支"。
     */
    private static final Set<String> SORT_FIELDS = Set.of("createdAt", "fileSize", "updatedAt");

    private static final String SORT_DEFAULT = "createdAt";

    /** 重建索引时 {@code index_version} 的兜底起点，与 DDL 的 {@code DEFAULT 1} 一致 */
    private static final int DEFAULT_INDEX_VERSION = 1;

    /** 上传时 {@code kb_doc.index_version} 的起点。与 DDL 的 {@code DEFAULT 1} 一致 */
    private static final int INITIAL_INDEX_VERSION = 1;

    /**
     * 回调地址，<b>只用相对路径</b>（待定项 ⑩ 的答案）。
     *
     * <p>Java 不拼自己的绝对地址，是因为它<b>不知道自己对外是哪个地址</b> ——
     * 本机是 {@code 127.0.0.1:8081}、nginx 后面是 {@code /api} 前缀、容器里是服务名。
     * 让 kb-ai 用它的 {@code KB_AI_JAVA_BASE_URL} 去拼（它本来就知道 Java 在哪，
     * 因为回调是它发出来的），比在 Java 里维护一份"我自己的地址"可靠得多 ——
     * 后者一定会和实际部署漂移，而漂移的症状是"回调打到了另一个环境"。
     * kb-ai 的 {@code Settings#callback_url()} 对相对路径正是这么处理的。
     */
    private static final String CALLBACK_PATH = "/internal/ai/callback/ingest";

    /**
     * 允许上传的后缀 → {@code kb_doc.file_type} 的归一映射。
     *
     * <p><b>这张表必须与 kb-ai 的 {@code SUPPORTED_FILE_TYPES} 一致</b>
     * （{@code app/api/ingest.py}），否则会出现"上传成功、解析必失败"：
     * 我们收下了文件、落了库、投了任务，Python 回一个 400「不支持的 fileType」，
     * 文档最终 {@code FAILED} —— 而用户看到的是一条"解析失败"，会以为是文件坏了。
     *
     * <p><b>{@code .doc} 被刻意排除</b>，尽管 §3.5.1 的后缀白名单里写了它：
     * Word 97-2003 的二进制 {@code .doc} 需要 {@code antiword} / LibreOffice 才能取正文，
     * kb-ai 没有这个能力（它只认 {@code docx} 这条 OOXML 路径）。
     * 收下它等于制造一批注定失败的文档，所以这里明确拒绝并提示另存为 {@code .docx} ——
     * 用户改一下另存为就行，比"传上去、等一会、看到解析失败、再猜为什么"好得多。
     * 这一处收窄要回填权威文档 §3.5.1 的后缀白名单。
     *
     * <p>{@code markdown} / {@code text} 归一成 {@code md} / {@code txt}：
     * kb-ai 收两种写法，但库里只该有一种 —— 否则 {@code file_type} 的取值集合
     * 会随着用户传什么后缀而变，前端按类型筛选就没法写。
     */
    private static final Map<String, String> EXT_TO_FILE_TYPE = Map.of(
            "pdf", "pdf",
            "docx", "docx",
            "md", "md",
            "markdown", "md",
            "txt", "txt",
            "text", "txt");

    /** 下载时按 {@code file_type} 给的 MIME。{@code docx} 是 OOXML 的固定长串，别手打 */
    private static final Map<String, String> FILE_TYPE_TO_MIME = Map.of(
            "pdf", "application/pdf",
            "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "md", "text/markdown;charset=UTF-8",
            "txt", "text/plain;charset=UTF-8");

    /** {@code kb_doc.file_name} 是 {@code VARCHAR(255)}，超了会被 MySQL 截断或报错，先拦 */
    private static final int MAX_FILE_NAME_LENGTH = 255;

    /** {@code kb_doc.title} 同样是 {@code VARCHAR(255)} */
    private static final int MAX_TITLE_LENGTH = 255;

    /**
     * 在线预览最多返回的字符数。
     *
     * <p>20 万字符约 400KB（UTF-8），足够看一份制度文档；再大就会让
     * JSON 序列化和浏览器渲染都开始卡。超出的部分截断，并如实告诉前端
     * {@code truncated=true} —— 静默截断比"只能下载"更糟。
     */
    private static final int PREVIEW_MAX_CHARS = 200_000;

    /** 预览读取 / 解压时最多吃进的字节数（防超大文件和 zip 炸弹） */
    private static final int PREVIEW_MAX_BYTES = 4 * 1024 * 1024;

    /** XML 数字实体：{@code &#10;} / {@code &#xA;} */
    private static final Pattern XML_ENTITY = Pattern.compile("&#(x?)([0-9a-fA-F]+);");

    /**
     * 分片上传允许的最大片数。
     *
     * <p>不是为了"限制用户"，是为了让"已上传分片"这个列表、以及 {@code openAll} 里
     * 预先打开的那一堆流有一个已知上界。50MB 上限下，5MB 一片是 10 片、
     * 256KB 一片是 200 片 —— 200 已经足够宽松，而 100 万片那种请求
     * （{@code chunkSize=1}）会在 {@code openAll} 里直接打开十万个文件句柄。
     */
    private static final int MAX_CHUNK_TOTAL = 200;

    private final KbDocMapper kbDocMapper;
    private final KbPermissionService permissionService;
    private final UserService userService;
    private final KbService kbService;
    private final StorageService storage;
    private final AiClient aiClient;
    /**
     * 删文档时清 kb-ai 那边的切片。**不要再退回直接调 {@code aiClient.purge}** ——
     * 那个类里写了"必须放到提交后"和"失败只记日志"两件事，散在调用点上迟早会漏一处。
     */
    private final AiPurgeNotifier aiPurgeNotifier;
    private final StorageProperties storageProperties;
    /**
     * 分片上传的暂存区。
     *
     * <p>它只碰目录，不碰数据库 —— 会话的生命周期（最长 24 小时、随合并消失）与
     * {@code kb_doc} 完全不同，不该进同一张表。理由写在 {@code UploadStaging} 的类注释里。
     */
    private final UploadStaging uploadStaging;
    /**
     * 只用来校验 {@code extraMeta} 是不是合法 JSON。
     *
     * <p>注入 Spring 那个共享的 {@code ObjectMapper} 而不是自己 {@code new} 一个：
     * 共享的那个带着全局配置（日期格式、未知字段处理）。这里确实用不上那些配置，
     * 但自己 new 一个会让人以为"这两个 mapper 的解析结果可能不同"，
     * 而这个类唯一的用途是判断"能不能解析"，用哪个都一样 —— 那就用现成的，少一个对象。
     */
    private final ObjectMapper objectMapper;

    // ------------------------------------------------------------------
    // 读
    // ------------------------------------------------------------------

    @Override
    public PageResult<DocVO> page(DocQuery query) {
        LoginUser current = UserContext.require();
        int pageNum = query.getPageNum();
        int pageSize = query.getPageSize();

        List<Long> scope = resolveScope(current, query.getKbId());
        if (scope.isEmpty()) {
            // 必须在这里短路：下面那条 SQL 用了 `kb_id IN (...)`，
            // 空集合会拼出 `IN ()`，MySQL 直接语法错误。与 KbServiceImpl#page 同一条规矩。
            log.debug("用户无可访问知识库，文档列表直接返回空页 userId={}", current.id());
            return PageResult.empty(pageNum, pageSize);
        }

        String status = normalizeStatus(query.getStatus());
        String keyword = trimToNull(query.getKeyword());
        String sortBy = normalizeSortBy(query.getSortBy());
        String order = normalizeOrder(query.getOrder());

        long total = kbDocMapper.countList(scope, status, keyword);
        if (total == 0) {
            return PageResult.of(List.of(), 0, pageNum, pageSize);
        }

        List<DocListRow> rows = kbDocMapper.selectList(
                scope, status, keyword, sortBy, order, pageSize, (pageNum - 1) * pageSize);

        // 只查**这一页**里出现过的上传人，不是全表。
        // 一页 10 行最多 10 个 ID，去重后通常更少 —— 这是"不做 N+1"和"不拉全表"之间的那条线。
        Map<Long, String> names = userService.idToName(uploadedByIds(rows));

        List<DocVO> list = rows.stream()
                .map(row -> DocConverter.toVO(row, nameOf(names, row.getUploadedBy())))
                .toList();
        log.debug("文档列表 userId={} 范围={} 本页={} 总数={}",
                current.id(), scope.size(), rows.size(), total);
        return PageResult.of(list, total, pageNum, pageSize);
    }

    @Override
    public DocDetailVO detail(Long id) {
        // 先判"存不存在"再判权限，顺序与 KbServiceImpl#detail 一致，
        // 对应文档 §3.5.6 与 §3.3.3 的字段表里那两个不同的失败码（10004 / 10003）。
        DocDetailRow row = kbDocMapper.selectDetailById(id);
        if (row == null) {
            throw new BizException(ResultCode.NOT_FOUND, "文档不存在：" + id);
        }
        permissionService.requireRead(UserContext.require(), row.getKbId());
        return DocConverter.toDetailVO(row, uploaderName(row.getUploadedBy()));
    }

    @Override
    public DocStatusSnapshot status(Long id) {
        DocStatusRow row = requireRow(id);
        permissionService.requireRead(UserContext.require(), row.getKbId());

        DocStatusVO vo = DocConverter.toStatusVO(
                row.getId(), row.getStatus(), row.getChunkCount(), row.getErrorMessage());
        // 弱 ETag：语义等价即视为同一版。带 indexVersion，理由见 DocStatusSnapshot 的注释。
        String etag = "W/\"" + row.getId() + "-" + vo.status() + "-" + row.getIndexVersion()
                + "-" + vo.chunkCount() + "\"";
        return new DocStatusSnapshot(etag, vo);
    }

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    @Override
    @Transactional
    public void delete(Long id) {
        LoginUser current = UserContext.require();
        DocStatusRow row = requireRow(id);
        permissionService.requireWrite(current, row.getKbId());

        guardNotBusy(row, "删除");

        // 对象键要在删除**之前**读。两个理由：
        // ① deleteById 是逻辑删除，行还在，但"先读后删"让这段不依赖
        //    "逻辑删除会不会顺手清别的列"这种假设；
        // ② 这里单独查一次实体，而不是把 oss_key 加进 DocStatusRow —— 那个 DTO 被
        //    状态轮询（每 2 秒一次）和重建索引共用，为了一次删除给它加一列对象键，
        //    等于给 oss_key 多开一条泄露路径（详情接口刻意不查它，就是同一个理由）。
        KbDoc doc = kbDocMapper.selectById(id);
        String ossKey = doc == null ? null : doc.getOssKey();

        // 逻辑删除本行。MyBatis-Plus 的 deleteById 会按逻辑删除配置生成 UPDATE ... SET deleted = 1
        kbDocMapper.deleteById(id);

        // 【原来这里还有一句"先删切片元数据"】2026-10-19 起没有了：kb_doc_segment 整张表被删掉
        // （V7）。切片的唯二副本是 kb-ai 的 chunk 表 —— 那一个由下面的 AiPurgeNotifier 清。
        // 留一张"永远 0 行"的表 + 一句"删 0 行"的调用是最坏的状态：它看起来在工作。
        log.info("删除文档 id={} kbId={} 操作者={}", id, row.getKbId(), current.id());

        // 【对象文件删在事务提交之后，失败不回滚】本方法带 @Transactional，
        // 而文件删除回滚不了：先删文件、再提交失败，数据库会回到"文档还在"、
        // 磁盘上却没有字节了 —— 下载立刻 10004，重建索引也救不回来（源文件没了）。
        // 推迟到提交后，最坏结果是"库已删、磁盘剩一个孤儿"，而那条 deleted = 1 的行
        // 还留着 oss_key，补偿任务能照着它清。判据见 AfterCommit 的类注释。
        AfterCommit.run(() -> deleteQuietly(ossKey, "删除文档 docId=" + id));

        // 【向量切片在提交后清掉】§3.5.8 的语义包含"投递删向量任务"，
        // 这一步到 2026-10-19 才有地方落：kb-ai 提供了 POST /ai/purge（文档 §4.6）。
        // 同样放进 AfterCommit —— 理由与上面的对象文件相同，而且这里更硬一层：
        // 提交前就把切片清了、事务随后回滚，那份文档会变成"记录还在、检索不到"，
        // 没有任何接口会报错。失败只记 ERROR（见 AiPurgeNotifier 的类注释）。
        aiPurgeNotifier.purgeDocsAfterCommit(row.getKbId(), List.of(id), "删除文档 docId=" + id);

        // 没有对象键 = 历史上传未完成（文件从没落过盘）。这不影响上面的清理，
        // 但值得留一条 INFO：排查"这个文档为什么下载不了"时，缺对象键是最常见的原因。
        if (!StringUtils.hasText(ossKey)) {
            log.info("文档 {} 没有对象键（历史上传未完成），对象存储无需清理", id);
        }
    }

    /**
     * 重建索引（§3.5.9）：版本 +1、把文档推回 {@code PENDING}，并<b>真投递一次</b>
     * {@code /ai/ingest}。
     *
     * <p><b>这个方法在 2026-10-19 之前是"只改元数据、不投递"的</b>，因为投递需要文档
     * <b>原来的</b> {@code dept_id}，而那个值库里没有（{@code kb_doc_segment} 也没写入方，
     * 待定项 ①）。结论是文档从 {@code FAILED} 变 {@code PENDING} 然后永远停住 ——
     * 比直接失败更糟。V6 给 {@code kb_doc} 补了 {@code dept_id} 之后这条路才通。
     *
     * <p><b>没有 {@code @Transactional}</b>，两个理由（与 {@code #upload} 同源）：
     * <ol>
     *   <li>方法体里有一次外部 HTTP 调用，最坏等满 {@code kb.ai.read-timeout}（60s）。
     *       放进事务等于让一个数据库连接被占住一分钟，十来个并发就能把连接池耗光。</li>
     *   <li><b>回滚在这里是有害的</b>。如果 Python 已受理、而事务随后因为别的原因回滚，
     *       结果就是"Python 在处理第 N+1 版、Java 库里还是第 N 版" —— 那条回调会被
     *       版本判据当成 {@code UNKNOWN_VERSION} 丢掉，文档卡在 {@code PENDING}。
     *       显式补偿（{@link #compensateReindexFailure}）比隐式回滚可控。</li>
     * </ol>
     * 而数据库这边只有<b>一条</b> UPDATE，它本身就是原子的，加事务不会更安全。
     *
     * <p><b>判断顺序不能换</b>：
     * <ol>
     *   <li><b>投递的前提数据</b>（{@code dept_id} / {@code oss_key}）→ 缺了先拒绝。
     *       必须排在改数据之前：先把状态推成 {@code PENDING} 再发现"没法投递"，
     *       文档就卡死了（{@code guardNotBusy} 不放行非终态）。</li>
     *   <li><b>条件更新</b>（乐观锁）→ 0 行说明并发改动，直接失败。</li>
     *   <li><b>投递</b> → 失败则补偿回重建之前那一版。</li>
     * </ol>
     */
    @Override
    public ReindexVO reindex(Long id) {
        LoginUser current = UserContext.require();
        DocStatusRow row = requireRow(id);
        permissionService.requireWrite(current, row.getKbId());

        guardNotBusy(row, "重建索引");

        // ---- 1. 投递的前提数据，在动任何数据之前全部校验 ----
        // 这里单独查一次实体，而不是给 DocStatusRow 加列：那个窄视图服务
        // 2 秒一次的轮询（§3.5.7），给它加 oss_key 等于多开一条泄露路径
        // （详情接口刻意不查这一列，同一个理由）。重建索引是低频操作，多一次查询无所谓。
        KbDoc doc = kbDocMapper.selectById(id);
        if (doc == null) {
            // requireRow 刚查过，走到这里说明这中间被并发删除了。按"不存在"处理，与其它接口一致。
            throw new BizException(ResultCode.NOT_FOUND, "文档不存在：" + id);
        }
        if (doc.getDeptId() == null) {
            // V6 之前上传的历史文档。**绝不能拿操作者的部门顶替** —— 那会把文档悄悄挪进
            // 另一个部门的可见范围（权限错乱，不是精度损失）。也不能"只改版本号不投递"：
            // 文档会停在 PENDING 且无人处理，用户连重试都点不了。
            throw new BizException(ResultCode.DOC_STATUS_ILLEGAL,
                    "这份文档上传时没有记录部门归属（早期版本），无法重建索引。请重新上传该文件。");
        }
        if (!StringUtils.hasText(doc.getOssKey())) {
            // 历史上传只完成一半的行：库里有点记录、磁盘上没有字节。
            // 投递出去 kb-ai 也只会在取文件那一步失败，不如现在就拒绝并说清楚。
            throw new BizException(ResultCode.DOC_STATUS_ILLEGAL,
                    "这份文档没有可读取的源文件（上传未完成），无法重建索引。请重新上传该文件。");
        }

        int currentVersion = row.getIndexVersion() == null ? DEFAULT_INDEX_VERSION : row.getIndexVersion();
        int newVersion = currentVersion + 1;

        // ---- 2. 先把元数据推到新版本，再投递 ----
        // 顺序不能反：Python 收到任务会**立刻**回一条带 indexVersion 的回调，而
        // DocIngestServiceImpl 的判据是"版本不等即丢弃"。先投递的话库里还是旧版本，
        // 那条回调会被判成 UNKNOWN_VERSION 丢掉，文档就永远停在 PENDING 了。
        int updated = kbDocMapper.resetForReindex(
                id, row.getStatus(), row.getIndexVersion(), newVersion, DocStatus.PENDING.name());
        if (updated == 0) {
            log.warn("重建索引的条件更新落空（并发改动）docId={} 期望状态={} 期望版本={}",
                    id, row.getStatus(), row.getIndexVersion());
            throw new BizException(ResultCode.DOC_STATUS_ILLEGAL,
                    "文档状态刚刚被改变，请刷新后重试");
        }

        // ---- 3. 投递解析任务 ----
        // 【这一行只在内存里改，不落库】buildIngestReq 读的是 doc.getIndexVersion()，
        // 而 doc 是第 1 步查出来的**旧行**（版本还是 N）。新版本号已经由
        // resetForReindex 写进库了，这里把它同步到内存对象上，否则投递出去的
        // indexVersion 是 N —— Python 的回调也会带 N，被版本判据当旧版本丢掉。
        doc.setIndexVersion(newVersion);
        try {
            KbDetailVO kb = kbService.detail(row.getKbId());
            AiIngestResp resp = aiClient.ingest(buildIngestReq(doc, kb, current, doc.getDeptId()));
            if (resp == null || !Boolean.TRUE.equals(resp.getAccepted())) {
                // accepted = false 是**正常响应**（kb-ai 可能因为版本重复而拒收），
                // 但对我们来说这次重建就是没开始 —— 没有人在处理这份文档。
                throw new BizException(ResultCode.MQ_SEND_FAILED, "解析任务未被受理，请稍后重试");
            }
            log.info("重建索引已投递 docId={} kbId={} deptId={} 版本 {} -> {} taskId={} 操作者={}",
                    id, row.getKbId(), doc.getDeptId(), currentVersion, newVersion,
                    resp.getTaskId(), current.id());
        } catch (RuntimeException e) {
            compensateReindexFailure(id, row, currentVersion, newVersion, e);
            if (e instanceof BizException biz && biz.getResultCode() == ResultCode.MQ_SEND_FAILED) {
                throw biz;
            }
            throw new BizException(ResultCode.MQ_SEND_FAILED, "解析任务投递失败，请稍后重试");
        }

        return new ReindexVO(DocConverter.str(id), DocStatus.PENDING.name(), newVersion);
    }

    /**
     * 重建索引投递失败后的补偿：把文档退回重建之前那一版。
     *
     * <p><b>不补偿的后果是死胡同</b>：{@code guardNotBusy} 只放行终态，停在
     * {@code PENDING} 的文档连重建索引都点不了，而没有任何服务在处理它。
     *
     * <p><b>为什么退回旧版而不是标 {@code FAILED}</b>：投递失败时旧版本的切片在 kb-ai 里
     * 还在（清理是下一次 ingest 按版本覆盖做的），检索引擎照样能命中上一版的内容。
     * 标成 {@code FAILED} 等于告诉用户"这份文档不可用"，与事实不符；
     * 退回旧版则如实是"还是上一版，什么都没动"。
     *
     * <p>补偿本身失败只打 ERROR，<b>不往外抛</b>：调用方马上要抛的是原始的投递失败原因，
     * 把它换掉会让排查的人以为问题出在补偿上。
     */
    private void compensateReindexFailure(Long id, DocStatusRow row,
                                         int currentVersion, int newVersion, RuntimeException cause) {
        try {
            int rows = kbDocMapper.restoreAfterFailedReindex(id, DocStatus.PENDING.name(), newVersion,
                    row.getStatus(), currentVersion, row.getChunkCount(), row.getErrorMessage());
            if (rows == 0) {
                log.error("重建索引投递失败，且**回退补偿没有生效** docId={} 期望退回 {} / 版本 {}"
                                + " —— 这行在补偿之前被别的操作改过了，请人工核对该文档的状态",
                        id, row.getStatus(), currentVersion, cause);
                return;
            }
            log.warn("重建索引投递失败，已退回重建前状态 docId={} {} / 版本 {}",
                    id, row.getStatus(), currentVersion, cause);
        } catch (RuntimeException e) {
            log.error("重建索引投递失败后的回退补偿**本身失败** docId={} —— 该文档可能停在 "
                    + "PENDING 且没有任何人在处理它，需要人工重置状态", id, e);
        }
    }

    /**
     * 取单个切片原文（§3.5.11）。
     *
     * <p>这个方法是"两道校验 + 一次转发"，没有别的逻辑：
     * <ol>
     *   <li><b>这份文档在不在、这个人能不能读</b> —— 与详情/下载同一套（{@code 10004 / 10003}）；</li>
     *   <li><b>这个 segmentId 配不配这份文档</b> —— 判据就是 ID 的形态
     *       {@code {docId}-{indexVersion}-{chunkIndex}}。**不查任何表**，这正是
     *       "把 docId 编进 ID"的好处：{@code kb_doc_segment} 删掉之后（V7）
     *       Java 侧已经没有任何地方能查"这个切片存不存在"了；</li>
     *   <li>转发给 kb-ai 的 {@code /ai/segment}，把结果原样搬回来。</li>
     * </ol>
     *
     * <p><b>顺序不能换</b>：先判权限再判 ID 形态。反过来的话，一个没有库权限的人
     * 可以通过"ID 形态对不对"的报错（10001 vs 10003）探出"这份文档存在、这个 ID 编得对" ——
     * 那是信息泄露，虽然很小，但没有任何理由给它。
     */
    @Override
    public DocSegmentVO segment(Long id, String segmentId) {
        LoginUser current = UserContext.require();
        DocStatusRow row = requireRow(id);
        permissionService.requireRead(current, row.getKbId());

        // 用 "id + -" 而不是 "id"：否则文档 1 会把文档 10 的片段认成自己的
        String expectedPrefix = id + "-";
        if (!StringUtils.hasText(segmentId) || !segmentId.startsWith(expectedPrefix)) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "segmentId 与文档不匹配：" + segmentId + " 不属于文档 " + id);
        }

        AiSegment seg = aiClient.segment(segmentId);
        if (seg == null) {
            // kb-ai 的契约是"取不到就 404"，走到这里说明它回了 200 却没给体。
            // 当成"取不到"，别 NPE —— 空指针会变成 99999，把一次可预期的失效报成系统故障。
            log.warn("kb-ai 对 /ai/segment 返回了空响应体 segmentId={}", segmentId);
            throw new BizException(ResultCode.NOT_FOUND, "该引用已失效");
        }
        // 再核一次 docId。前缀判据只能挡住"明显不是这份文档"的 ID，挡不住
        // "ID 编得像、kb-ai 却说它属于另一份文档"—— 那种情况说明两侧对 ID 的理解已经不一致，
        // 与其把别人的正文返回去，不如报失效。
        if (seg.getDocId() != null && !String.valueOf(id).equals(seg.getDocId())) {
            log.error("切片归属对不上 segmentId={} 请求的docId={} kb-ai回的docId={}",
                    segmentId, id, seg.getDocId());
            throw new BizException(ResultCode.NOT_FOUND, "该引用已失效");
        }

        return new DocSegmentVO(
                seg.getSegmentId(),
                seg.getDocId(),
                seg.getDocTitle(),
                seg.getContent(),
                seg.getHeadingPath(),
                seg.getPageNo(),
                // 分数的口径见 DocSegmentVO 的注释：kb-ai 这个接口不返分数，
                // 所以实际是 null。这里原样透传而不是填 0 —— "没算过"和"得了 0 分"是两件事。
                seg.getScore());
    }

    // ------------------------------------------------------------------
    // 上传 / 下载（§3.5.1 / §3.5.10）
    // ------------------------------------------------------------------


    /**
     * 上传（§3.5.1）。
     *
     * <p><b>这个方法刻意没有 {@code @Transactional}</b>，两个理由，都不是风格问题：
     * <ol>
     *   <li><b>事务里不该有外部 HTTP 调用。</b> 投递 {@code /ai/ingest} 要打一次 Python，
     *       最坏情况要等满 {@code kb.ai.read-timeout}（60s）。把它放进事务，等于
     *       让一个数据库连接被占住 60 秒 —— 十来个并发上传就能把连接池耗光，
     *       而那时全站的所有接口都开始超时，看起来像"数据库挂了"。</li>
     *   <li><b>数据库这边只有一条 INSERT。</b> 单语句本身就是原子的，加事务不会让它更安全；
     *       而"文件已经写进磁盘"这件事本来就不在事务里，回滚也管不到它。
     *       真要保证一致，靠的是下面每一步的<b>显式补偿</b>，不是事务。</li>
     * </ol>
     *
     * <p>顺序也是刻意排的：<b>所有校验都在写盘之前</b>。因为一次拒绝（后缀不对、超限、
     * extraMeta 不是 JSON）如果发生在写盘之后，就得再删一遍文件 ——
     * 而"删文件"这个动作本身也会失败，于是失败路径上又长出新的失败路径。
     */
    @Override
    public DocUploadVO upload(DocUploadForm form) {
        LoginUser current = UserContext.require();

        // ---- 1. 目标库必须存在、且当前用户有 WRITE ----
        // 先 detail 再 requireWrite：detail 内部先判"存不存在"（10004）再判 READ（10003），
        // 这样三种失败能分开 —— 库不存在 / 看都不给看 / 能看但不能改。
        Long kbId = IdUtils.parseLong(form.kbId(), "知识库 ID");
        KbDetailVO kb = kbService.detail(kbId);
        permissionService.requireWrite(current, kbId);

        // ---- 2. 部门归属：切片的权限过滤字段，缺了 kb-ai 会直接拒绝 ----
        // 判定与文案在 requireDeptId（分片上传的 init 用的是同一个方法）。
        long deptId = requireDeptId(current);

        // ---- 3. 文件本体：全部在写盘之前校验 ----
        MultipartFile file = form.file();
        if (file == null || file.isEmpty()) {
            // MultipartFile#isEmpty 在 size == 0 与"压根没有内容"两种情况下都是 true。
            // 选出来的空文件（0 字节）也走这里 —— 它的正确归宿是"拒绝"，而不是
            // "上传成功然后解析失败"。
            throw new BizException(ResultCode.PARAM_INVALID, "上传文件为空");
        }
        String fileName = safeFileName(file.getOriginalFilename());
        String fileType = resolveFileType(fileName);
        long size = file.getSize();
        long maxBytes = storageProperties.getMaxFileSize().toBytes();
        if (size > maxBytes) {
            // 与容器层那道闸门（spring.servlet.multipart.max-file-size）用同一个码和同一句文案，
            // 用户无论撞到哪一层看到的都一样。
            throw new BizException(ResultCode.DOC_TOO_LARGE,
                    "文件超过大小限制（上限 " + (maxBytes / 1024 / 1024) + " MB）");
        }
        String extraMeta = normalizeExtraMeta(form.extraMeta());

        // ---- 4. 查重（提醒级，30006）：先算 MD5、**不写盘** ----
        // 顺序与"所有校验都在写盘之前"那条方法注释同一理由：查重拒绝时不该留下
        // 孤儿对象文件。代价是放行时文件流被读两遍（一遍算 MD5、一遍边写边算）——
        // MultipartFile 的流可以重复读，50MB 上限内换"写盘前就能拒绝"是划算的。
        String fileMd5 = digestOnly(file);
        if (!form.allowDuplicate()) {
            KbDoc duplicate = kbDocMapper.selectDuplicate(kbId, fileMd5);
            if (duplicate != null) {
                // 不是闸门：文案只做提醒，确认后由前端带 allowDuplicate=true 重新提交。
                String existing = StringUtils.hasText(duplicate.getTitle())
                        ? duplicate.getTitle() : duplicate.getFileName();
                throw new BizException(ResultCode.DOC_DUPLICATE,
                        "该知识库已存在内容相同的文件「" + (existing == null ? fileName : existing)
                                + "」。如确认仍要上传，请重新提交并允许覆盖提醒");
            }
        }

        // ---- 5. 落盘（边写边算 MD5，一遍读完，不把文件读进内存）----
        String ossKey = newOssKey(fileType);
        fileMd5 = saveAndDigest(file, ossKey, size);

        // ---- 5. 落库 + 投递 ----
        // 这两步（以及它们各自的补偿）抽到 persistAndDispatch 里，因为分片上传的
        // complete（§3.5.4）走到这里之后要做的事**一模一样**：同样是"插一行 + 投一次
        // ingest + 任何一步失败都删干净"。复制一份的话，两条路上只要有一条后来加了
        // 一个补偿步骤，另一条就会静默地漏掉。
        KbDoc doc = persistAndDispatch(new DocDraft(
                kbId, kb, current, deptId, fileName, fileType, size, fileMd5, ossKey,
                titleOf(form.title(), fileName), trimToNull(form.tags()), extraMeta));

        return new DocUploadVO(
                DocConverter.str(doc.getId()),
                KbDoc.STATUS_PENDING,
                // 秒传没做。恒 false 而不是"装作查了一下" —— 理由见 DocUploadVO 的类注释。
                false,
                fileName,
                size,
                fileMd5,
                fileType,
                INITIAL_INDEX_VERSION);
    }

    // ------------------------------------------------------------------
    // 落库 + 投递（直传 §3.5.1 与分片合并 §3.5.4 共用）
    // ------------------------------------------------------------------

    /**
     * 一份"待落库并投递"的文档草稿。
     *
     * <p><b>为什么要有这个东西</b>：直传与分片合并的<b>后半段完全一样</b>（插一行
     * {@code kb_doc} → 投一次 {@code /ai/ingest} → 任何一步失败都要删干净），
     * 而前半段完全不同（一个从 {@code MultipartFile} 边写边算 MD5，一个从分片里拼）。
     * 抽成一个参数对象，比给 {@code persistAndDispatch} 传 12 个位置参数安全：
     * 里面有三个相邻的 {@code String}（{@code fileName / fileType / fileMd5}），
     * 传错顺序编译通过、跑起来也"正常"，只有人去看库才发现文件名变成了 MD5。
     */
    private record DocDraft(long kbId,
                            KbDetailVO kb,
                            LoginUser current,
                            long deptId,
                            String fileName,
                            String fileType,
                            long fileSize,
                            String fileMd5,
                            String ossKey,
                            String title,
                            String tags,
                            String extraMeta) {
    }

    /**
     * 插一行 {@code kb_doc} 并投递解析任务；**任何一步失败都不留半成品**。
     *
     * <p>补偿的两条原则（与 {@code upload} 的方法注释同源，这里不重复）：
     * 落库失败 → 删对象文件；投递失败 → 删对象文件 + 逻辑删记录，并抛 {@code 50002}
     * 让用户重传，而不是标 {@code FAILED} 留一条没人处理的文档。
     *
     * @return 已落库、已投递的实体（{@code id} 已由 MyBatis-Plus 的雪花生成器填好）
     */
    private KbDoc persistAndDispatch(DocDraft draft) {
        KbDoc doc = new KbDoc();
        doc.setKbId(draft.kbId());
        // 归属部门落库（V6 新增）：切片元数据的 dept_id 来自它，而重建索引必须沿用
        // **文档原来的**归属，不能拿"点重建按钮那个人"的部门顶替。上传是唯一写它的地方。
        doc.setDeptId(draft.deptId());
        doc.setTitle(draft.title());
        doc.setFileName(draft.fileName());
        doc.setFileType(draft.fileType());
        doc.setFileSize(draft.fileSize());
        doc.setFileMd5(draft.fileMd5());
        doc.setOssKey(draft.ossKey());
        doc.setStatus(KbDoc.STATUS_PENDING);
        doc.setIndexVersion(INITIAL_INDEX_VERSION);
        doc.setTags(draft.tags());
        doc.setExtraMeta(draft.extraMeta());
        doc.setUploadedBy(draft.current().id());
        // chunk_count / ocr / heading_path_count 不设：它们是**解析结果**，
        // 上传这一刻还没有值，交给 DDL 的默认值（0）比在这里写 0 更不容易和解析侧的真值混淆。
        try {
            kbDocMapper.insert(doc);
        } catch (RuntimeException e) {
            deleteQuietly(draft.ossKey(), "元数据落库失败");
            log.error("文档元数据落库失败，已删除刚写入的文件 docId={} ossKey={}",
                    doc.getId(), draft.ossKey(), e);
            throw new BizException(ResultCode.STORAGE_ERROR, "保存文档元数据失败，请稍后重试");
        }

        try {
            AiIngestResp resp = aiClient.ingest(
                    buildIngestReq(doc, draft.kb(), draft.current(), draft.deptId()));
            if (resp == null || !Boolean.TRUE.equals(resp.getAccepted())) {
                // accepted = false 是**正常响应**，不是异常（kb-ai 可能因为版本过期/重复而拒收）。
                // 但对我们来说这次上传就是失败了 —— 没有人在处理这份文档。
                log.error("ingest 未被受理 docId={} kbId={} taskId={}",
                        doc.getId(), draft.kbId(), resp == null ? null : resp.getTaskId());
                throw new BizException(ResultCode.MQ_SEND_FAILED, "解析任务未被受理，请稍后重试");
            }
            log.info("文档上传成功 docId={} kbId={} type={} bytes={} md5={} taskId={} 操作者={}",
                    doc.getId(), draft.kbId(), draft.fileType(), draft.fileSize(),
                    draft.fileMd5(), resp.getTaskId(), draft.current().id());
        } catch (RuntimeException e) {
            // 【失败即无残留】不把状态标成 FAILED 再返回 200：上传失败意味着这一行
            // 根本不该存在，而 FAILED 是"解析失败了"的终态 —— 混用之后，
            // 一条"投递就没成功"的文档在界面上看起来像"解析失败"，而点重试也只是
            // 再投一次没有源文件的解析。删掉记录 + 删掉文件，让用户重传。
            deleteQuietly(draft.ossKey(), "投递失败");
            rollbackDoc(doc.getId());
            if (e instanceof BizException biz && biz.getResultCode() == ResultCode.MQ_SEND_FAILED) {
                throw biz;
            }
            log.error("解析任务投递失败，已回滚 docId={} ossKey={}", doc.getId(), draft.ossKey(), e);
            throw new BizException(ResultCode.MQ_SEND_FAILED, "解析任务投递失败，请稍后重试");
        }
        return doc;
    }

    // ------------------------------------------------------------------
    // 分片上传（§3.5.2 ~ §3.5.4）
    // ------------------------------------------------------------------

    /**
     * 初始化分片上传（§3.5.2）。
     *
     * <p><b>这个方法做的事是"把校验全部提前"</b>，而不是"建一个会话"。
     * 分片上传最贵的资源是用户的等待：一个 50MB 的文件传了十分钟、到 {@code complete}
     * 才被告知"这个类型不支持"或者"片数对不上"，那是纯浪费。所以后缀、大小、
     * {@code chunkSize}/{@code chunkTotal} 的算术关系、{@code fileMd5} 的形态、
     * {@code extraMeta} 是不是合法 JSON —— 全部在这里判完，会话才建。
     *
     * <p>与直传的一处刻意不同：<b>这里不写库、不写对象存储</b>。整个方法只碰暂存区
     * （一个目录 + 一个 properties 文件），所以不存在"建完会话但文件写坏了"这种中间态。
     */
    @Override
    public DocUploadInitVO initUpload(DocUploadInitForm form) {
        LoginUser current = UserContext.require();

        // ---- 1. 目标库存在 + 有 WRITE ----
        Long kbId = IdUtils.parseLong(form.kbId(), "知识库 ID");
        kbService.detail(kbId);
        permissionService.requireWrite(current, kbId);

        // ---- 2. 部门归属：与直传同一个口子（切片的权限过滤字段） ----
        long deptId = requireDeptId(current);

        // ---- 3. 文件名与类型（.doc 在这里就被拒，不是等到合并完）----
        String fileName = safeFileName(form.fileName());
        String fileType = resolveFileType(fileName);

        // ---- 4. 大小 ----
        long fileSize = form.fileSize();
        if (fileSize <= 0) {
            throw new BizException(ResultCode.PARAM_INVALID, "文件大小必须大于 0");
        }
        long maxBytes = storageProperties.getMaxFileSize().toBytes();
        if (fileSize > maxBytes) {
            throw new BizException(ResultCode.DOC_TOO_LARGE,
                    "文件超过大小限制（上限 " + (maxBytes / 1024 / 1024) + " MB）");
        }

        // ---- 5. 分片算术：chunkTotal 必须正好等于 ceil(fileSize / chunkSize) ----
        int chunkSize = form.chunkSize();
        int chunkTotal = form.chunkTotal();
        if (chunkSize <= 0) {
            throw new BizException(ResultCode.PARAM_INVALID, "chunkSize 必须大于 0");
        }
        if (chunkTotal <= 0 || chunkTotal > MAX_CHUNK_TOTAL) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "chunkTotal 必须在 1 ~ " + MAX_CHUNK_TOTAL + " 之间，当前 = " + chunkTotal);
        }
        long expectedChunks = (fileSize + chunkSize - 1) / chunkSize;
        if (expectedChunks != chunkTotal) {
            // **必须严格相等，不能取小的那个、也不能"以 chunkTotal 为准"**：
            // 片数写错时，合并出来的字节数一定不是 fileSize —— 最后表现成
            // "MD5 校验不通过"，而用户会去怀疑自己的文件。在这里拦住，
            // 一句"应该是 N 片"就能让人立刻明白哪里错了。
            throw new BizException(ResultCode.PARAM_INVALID,
                    "分片数与文件大小对不上：fileSize=" + fileSize + "、chunkSize=" + chunkSize
                            + " 应该是 " + expectedChunks + " 片，收到 " + chunkTotal);
        }

        // ---- 6. 内容指纹与额外元数据 ----
        String fileMd5 = normalizeMd5(form.fileMd5());
        String extraMeta = normalizeExtraMeta(form.extraMeta());

        // 顺手打扫过期会话。放在 init 里而不是定时任务里，理由见 UploadStaging#purgeExpired
        uploadStaging.purgeExpired();

        String uploadId = uploadStaging.create(new UploadStaging.Session(
                kbId, fileName, fileSize, fileMd5, chunkSize, chunkTotal, deptId,
                current.id(), form.title(), form.tags(), extraMeta, System.currentTimeMillis()));
        log.info("分片上传会话已建 uploadId={} kbId={} file={} bytes={} chunk={}x{} 操作者={}",
                uploadId, kbId, fileName, fileSize, chunkSize, chunkTotal, current.id());

        // fastUpload 恒 false、docId 恒 null：秒传没做，理由与 DocUploadVO 的注释同源。
        return new DocUploadInitVO(uploadId, false, null, List.of());
    }

    /**
     * 上传一个分片（§3.5.3）。
     *
     * <p><b>重复上传同一序号 = 覆盖</b>（契约要求幂等）：断点续传的客户端不需要知道
     * "这一片到底收过没有"，无脑重传是安全的。
     *
     * <p><b>这里只判"会话是不是你的"，不判库权限</b>：每片都查一次授权对一个
     * 50MB 的文件是几十次多余查询，而 <b>{@code complete} 会重新判一次</b> ——
     * 中途被撤权的人最多白传几片，拿不到文档。这是刻意的取舍，不是漏判。
     *
     * @param declaredBytes 请求的 {@code Content-Length}；{@code -1} 表示客户端没给
     *                      （分块传输）。给了就必须与应有的字节数一致 ——
     *                      这是"客户端自己都说这片的长度不对"时最早能拦下来的地方
     */
    @Override
    public DocChunkVO uploadChunk(String uploadId, int partNumber, long declaredBytes, InputStream content) {
        LoginUser current = UserContext.require();
        UploadStaging.Session session = uploadStaging.read(uploadId);
        requireSessionOwner(session, current);

        if (partNumber < 1 || partNumber > session.chunkTotal()) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "partNumber 必须在 1 ~ " + session.chunkTotal() + " 之间，当前 = " + partNumber);
        }
        long expected = expectedPartSize(session, partNumber);
        if (declaredBytes >= 0 && declaredBytes != expected) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "分片 " + partNumber + " 的 Content-Length 不符：应为 " + expected + "，声明 " + declaredBytes);
        }

        uploadStaging.writePart(uploadId, partNumber, content, expected);
        return new DocChunkVO(partNumber, true);
    }

    /**
     * 合并分片并创建文档（§3.5.4）。
     *
     * <p>顺序与每一步的失败语义：
     * <ol>
     *   <li><b>权限重新判一次</b>（会话可能是昨天建的：库可能被删、授权可能被撤）；</li>
     *   <li><b>分片必须齐</b> —— 缺哪几片要说出来，一句"分片不全"没法排查；</li>
     *   <li><b>边拼边算 MD5</b>，写到对象存储，再与声明的值比对。<b>不等就直接拒绝</b>：
     *       用户会拿到一份"状态 READY、内容却不是自己传的文件"，那是最坏的结果；</li>
     *   <li><b>落库 + 投递</b>复用 {@link #persistAndDispatch}，补偿行为与直传完全一致；</li>
     *   <li><b>清掉会话</b>。清理失败不影响响应（会话会由下一次 init 的清扫收走）。</li>
     * </ol>
     *
     * <p><b>MD5 不符时不删分片</b>：那说明某一片传坏了，重传那一片再 {@code complete}
     * 就行。把会话删掉等于让用户重传整份文件 —— 而"不用重传整份"正是分片上传存在的理由。
     *
     * <p><b>全程 {@code lockComplete}</b>：两次并发 {@code complete} 会各落一条文档、
     * 各投一次解析，用户拿到两个 docId，而其中一份永远不会被引用（也让
     * {@code chunk_count} 对不上）。互斥靠一个标记文件，不引分布式锁。
     */
    @Override
    public DocUploadCompleteVO completeUpload(String uploadId, String fileMd5, boolean allowDuplicate) {
        LoginUser current = UserContext.require();
        UploadStaging.Session session = uploadStaging.read(uploadId);
        requireSessionOwner(session, current);

        // 权限重新判：会话活 24 小时，这期间"能写"这件事完全可能已经变了
        KbDetailVO kb = kbService.detail(session.kbId());
        permissionService.requireWrite(current, session.kbId());

        List<Integer> missing = uploadStaging.missingParts(uploadId, session.chunkTotal());
        if (!missing.isEmpty()) {
            throw new BizException(ResultCode.PARAM_INVALID, "分片不全，还缺：" + missing);
        }

        String expectedMd5 = normalizeMd5(StringUtils.hasText(fileMd5) ? fileMd5 : session.fileMd5());
        if (!expectedMd5.equals(session.fileMd5())) {
            // 两次说法不一致：不是"传输损坏"，是调用方拿错了文件（或者算错了）。
            // 提前拦住，别浪费一次完整的合并 + 一次存储写入。
            throw new BizException(ResultCode.PARAM_INVALID,
                    "请求里的 fileMd5 与初始化时登记的不一致，请重新发起上传");
        }

        // 与直传对称的重复提醒（30006）：MD5 在 init 时已登记，**不读任何字节**。
        if (!allowDuplicate) {
            KbDoc duplicate = kbDocMapper.selectDuplicate(session.kbId(), session.fileMd5());
            if (duplicate != null) {
                String existing = StringUtils.hasText(duplicate.getTitle())
                        ? duplicate.getTitle() : duplicate.getFileName();
                throw new BizException(ResultCode.DOC_DUPLICATE,
                        "该知识库已存在内容相同的文件「" + (existing == null ? session.fileName() : existing)
                                + "」。如确认仍要上传，请重新提交并允许覆盖提醒");
            }
        }

        String fileType = resolveFileType(session.fileName());
        uploadStaging.lockComplete(uploadId);
        try {
            String ossKey = newOssKey(fileType);
            MessageDigest md5 = newMd5();
            try (InputStream all = uploadStaging.openAll(uploadId, session.chunkTotal());
                 DigestInputStream digest = new DigestInputStream(all, md5)) {
                // 一遍读完：StorageService#save 会校验"实际写入 == 声明大小"，
                // DigestInputStream 顺便把整文件 MD5 算出来 —— 不需要再读第二遍。
                storage.save(ossKey, digest, session.fileSize());
            } catch (IOException e) {
                deleteQuietly(ossKey, "合并分片失败");
                throw new BizException(ResultCode.STORAGE_ERROR, "合并分片失败：" + e.getMessage());
            } catch (RuntimeException e) {
                deleteQuietly(ossKey, "合并分片失败");
                throw e;
            }

            String actualMd5 = HexFormat.of().formatHex(md5.digest());
            if (!actualMd5.equals(expectedMd5)) {
                deleteQuietly(ossKey, "MD5 校验不通过");
                log.warn("分片合并后 MD5 不符 uploadId={} 期望={} 实际={}（分片已保留，可重传后重试）",
                        uploadId, expectedMd5, actualMd5);
                throw new BizException(ResultCode.PARAM_INVALID,
                        "合并后的 MD5 与声明的值不符（可能某个分片传输损坏）。分片已保留，"
                                + "重传出问题的分片后可以重新合并");
            }

            KbDoc doc = persistAndDispatch(new DocDraft(
                    session.kbId(), kb, current, session.deptId(),
                    session.fileName(), fileType, session.fileSize(), actualMd5, ossKey,
                    titleOf(session.title(), session.fileName()),
                    trimToNull(session.tags()),
                    trimToNull(session.extraMeta())));

            uploadStaging.discard(uploadId);
            log.info("分片上传合并完成 docId={} uploadId={} bytes={} md5={}",
                    doc.getId(), uploadId, session.fileSize(), actualMd5);
            return new DocUploadCompleteVO(DocConverter.str(doc.getId()), KbDoc.STATUS_PENDING);
        } finally {
            uploadStaging.unlockComplete(uploadId);
        }
    }

    /**
     * 下载原始文件（§3.5.10）。需所属库 {@code READ} 及以上。
     *
     * <p>用 {@code BaseMapper#selectById} 而不是 {@code selectDetailById}：后者
     * <b>刻意不查 {@code oss_key}</b>（§3.5.6 的"不下发"在 SQL 层面就落实了），
     * 而这里正需要它。用 {@code selectById} 还有个附带好处 ——
     * 它自动带 {@code deleted = 0}，已删除文档查出来是 {@code null}，走 10004。
     */
    @Override
    public DocDownload download(Long id) {
        LoginUser current = UserContext.require();

        KbDoc doc = kbDocMapper.selectById(id);
        if (doc == null) {
            throw new BizException(ResultCode.NOT_FOUND, "文档不存在：" + id);
        }
        permissionService.requireRead(current, doc.getKbId());

        String ossKey = doc.getOssKey();
        if (!StringUtils.hasText(ossKey)) {
            // 这个分支不是"理论上的"：本接口落地之前上传的文档一行都没有 oss_key
            // （`kb_doc.oss_key` 至今没有写入方），以及"落盘成功但落库前进程被杀"的历史数据。
            // 给它 10004 而不是 50001：文件确实不存在，不是存储坏了。
            log.warn("文档没有对象键，无法下载 docId={} status={}", id, doc.getStatus());
            throw new BizException(ResultCode.NOT_FOUND,
                    "该文档没有可下载的原始文件（上传未完成或已被清理）");
        }

        // 先取真实长度再开流：如果文件不在了，size() 就会抛 10004，
        // 不会出现"已经 open 了一个流、然后在拼响应头时才发现拿不到长度"。
        long size = storage.size(ossKey);
        InputStream content = storage.open(ossKey);
        log.info("下载文档 docId={} kbId={} type={} bytes={} 操作者={}",
                id, doc.getKbId(), doc.getFileType(), size, current.id());
        return new DocDownload(doc.getFileName(), contentTypeOf(doc.getFileType()), size, content);
    }

    /**
     * 在线预览（§3.5.12）。需所属库 {@code READ} 及以上。
     *
     * <p><b>和下载共用同一条权限判定</b>（{@code requireRead}），没有放宽：
     * 能看见这条文档的人才能预览，预览不是"分享链接"。
     *
     * <p><b>PDF 为什么不在服务端抽文本</b>：浏览器自带的 PDF 阅读器更保真
     * （分页、缩放、复制），抽成纯文本反而是降级。这里只回 {@code mode=pdf}，
     * 前端拿下载接口的字节造 Blob URL 塞进 iframe。
     *
     * <p><b>docx 为什么用 JDK 的 zip 自己拆</b>：{@code .docx} 就是 zip +
     * {@code word/document.xml}，预览只需要"文字按段落出来"，不需要样式。
     * 为一次预览引入 POI（10MB+）不划算，也不该把权限判定绕到 kb-ai 去。
     *
     * @throws BizException 文档不存在 / 无库权限 {@code 10003} /
     *                      没有原始文件 {@code 10004} / 读取或解包失败 {@code 50001}
     */
    @Override
    public DocPreviewVO preview(Long id) {
        LoginUser current = UserContext.require();

        KbDoc doc = kbDocMapper.selectById(id);
        if (doc == null) {
            throw new BizException(ResultCode.NOT_FOUND, "文档不存在：" + id);
        }
        permissionService.requireRead(current, doc.getKbId());

        String ossKey = doc.getOssKey();
        if (!StringUtils.hasText(ossKey)) {
            throw new BizException(ResultCode.NOT_FOUND,
                    "该文档没有可预览的原始文件（上传未完成或已被清理）");
        }

        String type = doc.getFileType();
        long size = storage.size(ossKey);
        String fileName = doc.getFileName();

        if ("pdf".equals(type)) {
            return new DocPreviewVO(id, fileName, type, "pdf", null, false, size);
        }
        if (!"docx".equals(type) && !"md".equals(type) && !"txt".equals(type)) {
            return new DocPreviewVO(id, fileName, type, "unsupported", null, false, size);
        }

        TextPreview preview = extractPreviewText(ossKey, type);
        log.info("预览文档 docId={} kbId={} type={} chars={} truncated={} 操作者={}",
                id, doc.getKbId(), type, preview.text().length(), preview.truncated(), current.id());
        return new DocPreviewVO(id, fileName, type, "text", preview.text(), preview.truncated(), size);
    }

    // ------------------------------------------------------------------
    // 私有工具
    // ------------------------------------------------------------------

    /**
     * 算出这次列表要查哪些知识库。
     *
     * <p>传了 {@code kbId} 就用它，但先要求对该库有 READ —— 这是 §3.5.5"只返回当前用户
     * 有权访问的知识库下的文档"在最直接的那个问法上的实现。
     *
     * <p>这里对"库不存在"和"无权"都给 {@code 10003}，<b>不像 §3.3.3 那样分开成
     * 10004 / 10003</b>。理由是语义差异：详情接口的 ID 是"资源定位符"，
     * 分得清"没有这个资源"和"有这个资源但你没权"；而列表里的 {@code kbId} 只是一个
     * **过滤条件**，条件无效时最自然的回答是"这个条件你无权使用"，返回空列表则会让
     * 前端分不清"这个库真的没文档"和"我打错了 ID / 输错了权限"。
     */
    private List<Long> resolveScope(LoginUser user, String rawKbId) {
        String raw = trimToNull(rawKbId);
        if (raw == null) {
            return permissionService.accessibleKbIds(user);
        }
        Long kbId = IdUtils.parseLong(raw, "知识库 ID");
        permissionService.requireRead(user, kbId);
        return List.of(kbId);
    }

    /** 按 ID 取窄视图，不存在（或已逻辑删除）抛 10004 */
    private DocStatusRow requireRow(Long id) {
        DocStatusRow row = kbDocMapper.selectStatusById(id);
        if (row == null) {
            throw new BizException(ResultCode.NOT_FOUND, "文档不存在：" + id);
        }
        return row;
    }

    /**
     * 只有终态（{@code READY} / {@code FAILED}）才允许删除或重建。
     *
     * <p><b>为什么不是只拦 {@code PARSING}</b>：§3.5.8 的原文是"如 {@code PARSING} 中"，
     * "如"是举例。真正的分界是"Python 侧有没有一个任务正在写这个文档的向量" ——
     * {@code PENDING}（任务已投递、还没开始）、{@code EMBEDDING}（正在写）都满足。
     * 只拦 {@code PARSING} 的话，在 {@code EMBEDDING} 期间删掉文档，
     * 那批切片元数据会被当场清掉、而向量还在被写进去 —— 正是 §3.5.8 那句
     * "保证不残留"要防的事。
     *
     * <p>另外，{@code DocStatus#isTerminal} 是状态机自己的判定，不在这里重新列举状态名：
     * 将来加一个终态（比如 {@code CANCELLED}），这里不用改就跟着对。
     *
     * <p>没有提供 {@code force} 旁路参数（§3.5.8 的接口签名里也没有）。"强制删掉一个
     * 正在向量化的文档"的正确做法是等它结束、或者先让 Python 那边停下，
     * 而不是在 Java 这边绕过检查 —— 绕过去只是把问题变成一批清理不掉的孤儿向量。
     */
    private void guardNotBusy(DocStatusRow row, String action) {
        DocStatus status = DocStatus.find(row.getStatus());
        if (status != null && status.isTerminal()) {
            return;
        }
        // status == null 说明库里的值是脏的：既不能确认它空闲，也不能确认它忙。
        // 这种情况一律拒绝 —— 权限与状态判定失败时要往收紧的方向走。
        throw new BizException(ResultCode.DOC_STATUS_ILLEGAL,
                "文档当前状态为 " + row.getStatus() + "，" + action + "需要等它处理结束（READY 或 FAILED）");
    }

    /** 归一化并校验状态过滤条件。空 → null（不过滤）；认不出的值 → 10001 */
    private String normalizeStatus(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            return null;
        }
        DocStatus status = DocStatus.find(value);
        if (status == null) {
            throw new BizException(ResultCode.PARAM_INVALID, "status 取值不合法：" + raw);
        }
        return status.name();
    }

    /** 归一化并校验排序字段。空 → 默认 {@code createdAt}；不在白名单 → 10001 */
    private String normalizeSortBy(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            return SORT_DEFAULT;
        }
        if (!SORT_FIELDS.contains(value)) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "sortBy 只能是 createdAt / fileSize / updatedAt");
        }
        return value;
    }

    /**
     * 归一化排序方向，返回 {@code ASC} / {@code DESC}（大写）。
     *
     * <p>XML 那边比较的是大写字面量，所以归一在这里做一次、只做一次 ——
     * 让 SQL 里出现 {@code equalsIgnoreCase} 之类的判断是行不通的，
     * 而放开大小写又会让 XML 的 {@code <choose>} 需要写两遍分支。
     */
    private String normalizeOrder(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            return "DESC";
        }
        if ("asc".equalsIgnoreCase(value)) {
            return "ASC";
        }
        if ("desc".equalsIgnoreCase(value)) {
            return "DESC";
        }
        throw new BizException(ResultCode.PARAM_INVALID, "order 只能是 asc 或 desc");
    }

    /** 本页出现过的上传人 ID（去重、去掉 null）。空列表会让 idToName 直接返回空 Map，不查库 */
    private List<Long> uploadedByIds(List<DocListRow> rows) {
        return rows.stream()
                .map(DocListRow::getUploadedBy)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    /**
     * 取名字。查不到返回 {@code null}，**不兜底成空串** ——
     * "上传人未知（已被删除/停用）"和"上传人叫空字符串"是两回事，
     * 前端对前者应该显示占位符。与 {@code KbConverter} 处理 {@code ownerName} 同一套。
     */
    private String nameOf(Map<Long, String> names, Long id) {
        return id == null ? null : names.get(id);
    }

    /**
     * 单个 ID 取昵称。
     *
     * <p>不写成 {@code userService.idToName(List.of(id)).get(id)}：{@code List.of()} 不接受 null，
     * 而 {@code uploadedBy} 虽然 DDL 上是 {@code NOT NULL}，但"因为我们知道它不会是 null"
     * 和"代码里写死了必须非 null"是两回事 —— 后者会在将来某条只补了部分列的数据路径上炸。
     */
    private String uploaderName(Long uploadedBy) {
        return uploadedBy == null ? null : userService.idToName(List.of(uploadedBy)).get(uploadedBy);
    }

    private String trimToNull(String raw) {
        return StringUtils.hasText(raw) ? raw.trim() : null;
    }

    // ------------------------------------------------------------------
    // 上传 / 下载的私有工具
    // ------------------------------------------------------------------

    /**
     * 净化文件名。
     *
     * <p><b>这不是安全边界</b>，别把它当防护：对象键由 {@link #newOssKey} 用 UUID 生成，
     * 文件名的唯一去处是数据库那一列（{@code kb_doc.file_name}）和下载时的
     * {@code Content-Disposition}。所以这里<b>不</b>需要防 {@code ../} 穿越，
     * 也没打算靠它防。
     *
     * <p>它要做的是三件和"文件名"本身有关的事：
     * <ol>
     *   <li><b>剥掉路径</b> —— 老 IE 和某些代理会把整个本地路径塞进 {@code filename=}，
     *       库里存一个 {@code C:\Users\x\员工手册.pdf} 既难看又暴露客户端目录结构；</li>
     *   <li><b>去掉控制字符</b> —— 换行符会让日志错行，{@code \0} 在 MySQL 里会被截断，
     *       之后 {@code file_name} 就变成了半截字符串，而且没有任何报错；</li>
     *   <li><b>挡住长度</b> —— 超 255 字符时 MySQL 的行为取决于 {@code sql_mode}：
     *       严格模式报错（用户看到"系统繁忙"），非严格模式<b>静默截断</b>
     *       （库里是个残缺文件名）。两种都不好，所以在进 SQL 之前拦。</li>
     * </ol>
     */
    private static String safeFileName(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "读不到文件名 —— 请用 multipart/form-data 上传，并把文件字段命名为 file");
        }
        String name = raw.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        // \p{Cntrl} 覆盖 \0、\r、\n、\t 等全部控制字符
        name = name.replaceAll("\\p{Cntrl}", "").trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            throw new BizException(ResultCode.PARAM_INVALID, "文件名不合法");
        }
        if (name.length() > MAX_FILE_NAME_LENGTH) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "文件名过长（" + name.length() + " 字符，上限 " + MAX_FILE_NAME_LENGTH + "）");
        }
        return name;
    }

    /**
     * 由文件后缀得出 {@code kb_doc.file_type}（归一化后的值）。
     *
     * @throws BizException {@code 30001} 类型不在白名单
     */
    private static String resolveFileType(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String ext = dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        String type = EXT_TO_FILE_TYPE.get(ext);
        if (type != null) {
            return type;
        }
        if ("doc".equals(ext)) {
            // 单独一条文案：它不是"不支持这个类型"，而是"你这个类型改一下就能用"。
            // 混在通用文案里，用户只会看到一句"仅支持 PDF/Word/Markdown"，
            // 然后想"我这就是 Word 啊"。
            throw new BizException(ResultCode.DOC_TYPE_UNSUPPORTED,
                    "不支持 .doc（Word 97-2003 二进制格式）—— 请用 Word 打开后「另存为」.docx 再上传");
        }
        throw new BizException(ResultCode.DOC_TYPE_UNSUPPORTED,
                "仅支持 PDF / Word(.docx) / Markdown(.md) / 纯文本(.txt)，当前文件后缀："
                        + (ext.isEmpty() ? "无" : "." + ext));
    }

    /**
     * 校验 {@code extraMeta} 是合法 JSON，返回原文本（不重新序列化）。
     *
     * <p><b>为什么非要在 Java 侧解析一次</b>：{@code kb_doc.extra_meta} 在 MySQL 里是
     * {@code JSON} 列，非法 JSON 会让 INSERT 直接报错（3140 Invalid JSON text）。
     * 那个错误会被 {@code GlobalExceptionHandler} 兜成「系统繁忙」，
     * 而真实原因是"这个表单字段不是 JSON" —— 一个用户能自己改的问题被伪装成了服务故障。
     * 提前解析一次，成本是几微秒，换来一条说得清的 10001。
     *
     * <p>值得记一笔的是：这条断言<b>在 H2 上测不出来</b>（H2 的 JSON 列宽容得多），
     * 所以它的真正价值只有真库能体现 —— 属于本项目已知的"H2 盲区"之一。
     *
     * <p>返回原文本而不是 {@code readTree(...).toString()}：后者会重排键、把
     * {@code 1.0} 变成 {@code 1}、丢掉重复键。{"用户写进去的"和"读出来的一样"}
     * 比"规范化过的"更值得保留 —— {@code DocDetailVO} 也是原样下发 JSON 字符串的。
     */
    private String normalizeExtraMeta(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String value = raw.trim();
        try {
            objectMapper.readTree(value);
        } catch (RuntimeException e) {
            // Jackson 3 里解析失败抛的是 unchecked 的 JacksonException（不是 IOException），
            // 所以这里抓 RuntimeException 就够了 —— 抓 IOException 会编译不过。
            log.debug("extraMeta 不是合法 JSON：{}", e.getMessage());
            throw new BizException(ResultCode.PARAM_INVALID, "extraMeta 必须是合法的 JSON 字符串");
        }
        return value;
    }

    /** 标题：没传就取文件名（§3.5.1「默认取文件名」）。带后缀，那是用户看到的原始名字 */
    private static String titleOf(String rawTitle, String fileName) {
        String title = StringUtils.hasText(rawTitle) ? rawTitle.trim() : null;
        if (title == null) {
            return fileName;
        }
        if (title.length() > MAX_TITLE_LENGTH) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "标题过长（" + title.length() + " 字符，上限 " + MAX_TITLE_LENGTH + "）");
        }
        return title;
    }

    /**
     * 生成对象键：{@code yyyy/MM/<32位uuid>.<type>}。
     *
     * <p><b>为什么不用原始文件名当键</b>：中文名要 URL 编码、同名会互相覆盖、
     * 而 {@code ../} 之类的字符会让"键"变成路径。UUID 一次性解决这三件事。
     *
     * <p><b>为什么带 {@code yyyy/MM} 前缀</b>：单目录下堆几十万个文件时，
     * {@code ls}（以及某些文件系统的目录查找）会明显变慢，而按月分目录是人也能看懂的
     * 组织方式 —— 排查"上周传的文件在哪"时可以少翻很多。这也和对象存储的常见用法一致
     * （虽然 S3 本身是扁平的，但按前缀列目录是它的标准操作）。
     *
     * <p><b>扩展名用归一后的 {@code file_type}</b>，不是用户传的后缀：
     * 用户传 {@code .markdown}，键就是 {@code .md}。这样"键的后缀"和
     * "库里 {@code file_type} 列"永远一致，将来做清理任务时不用再猜。
     */
    private static String newOssKey(String fileType) {
        return LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy/MM"))
                + "/" + UUID.randomUUID().toString().replace("-", "") + "." + fileType;
    }

    /**
     * 一边落盘一边算 MD5，返回小写十六进制摘要。
     *
     * <p><b>为什么一遍读完</b>：{@code MultipartFile#getInputStream()} 可以重复调用，
     * 但每次都从头读 —— 分两遍（先算 MD5、再写盘）等于把 50MB 读两遍。
     * 包一层 {@link DigestInputStream} 是一次读、两个产出。
     */
    private String saveAndDigest(MultipartFile file, String ossKey, long size) {
        MessageDigest md5 = newMd5();
        try (InputStream raw = file.getInputStream();
             DigestInputStream digest = new DigestInputStream(raw, md5)) {
            storage.save(ossKey, digest, size);
            // 必须在这里取摘要：save 返回时流已经读到 EOF 了（它要读满 size 个字节）。
            // digest() 会返回摘要并重置，所以只能调一次。
            return HexFormat.of().formatHex(md5.digest());
        } catch (IOException e) {
            // 从 multipart 的临时文件读失败：通常是容器的临时目录满了或被清理了。
            // 用 50001 而不是 10001 —— 这不是用户填错了什么。
            log.error("读取上传文件失败 ossKey={} size={}", ossKey, size, e);
            throw new BizException(ResultCode.STORAGE_ERROR, "读取上传文件失败，请稍后重试");
        }
    }

    /**
     * 只算 MD5、**不写盘**。上传的查重步骤（{@code 30006}）用它 ——
     * 重复要被拒绝时，任何字节都不该落到对象存储上。
     *
     * <p>与 {@link #saveAndDigest} 的区别只有写盘那一步；失败报同一个 {@code 50001}，
     * 因为对用户来说"读不出来"就是读不出来，与这次读的目的无关。
     */
    private String digestOnly(MultipartFile file) {
        MessageDigest md5 = newMd5();
        try (InputStream raw = file.getInputStream();
             DigestInputStream digest = new DigestInputStream(raw, md5)) {
            byte[] buffer = new byte[8192];
            while (digest.read(buffer) != -1) {
                // 只求摘要，字节全部丢弃
            }
            return HexFormat.of().formatHex(md5.digest());
        } catch (IOException e) {
            log.error("计算上传文件 MD5 失败 fileName={}", file.getOriginalFilename(), e);
            throw new BizException(ResultCode.STORAGE_ERROR, "读取上传文件失败，请稍后重试");
        }
    }

    /** 组装 {@code /ai/ingest} 的请求体（§4.1）。字段名一个都不能改，理由见 {@code AiIngestReq} */
    private AiIngestReq buildIngestReq(KbDoc doc, KbDetailVO kb, LoginUser current, Long deptId) {
        AiIngestReq req = new AiIngestReq();
        req.setDocId(DocConverter.str(doc.getId()));
        req.setKbId(DocConverter.str(doc.getKbId()));
        // 每次投递都**现取**地址，不缓存。本地实现下它虽然稳定，但对象存储实现下
        // 它是短期预签名 URL —— 保持同一口径，换实现时这里不用回来改。
        req.setFileUrl(storage.fetchableUrl(doc.getOssKey()));
        req.setFileType(doc.getFileType());
        req.setDocTitle(doc.getTitle());
        // 切片的部门归属 = 上传人的部门。这是本接口唯一能拿到的、有明确语义的值：
        // "这份文档由哪个部门产出"。注意它不等于"谁能看这份文档"——
        // 那是知识库维度的 kbIds 在管（两个条件是 **AND**，见 kb-ai 的 visible_rows）。
        req.setDeptId(String.valueOf(deptId));
        // 【已知的语义不精确，写清楚免得将来误以为是 bug】
        // acl_dept_ids 在 kb-ai 那边**只写进元数据、不参与过滤**
        // （app/store/db.py 的 visible_rows 注释里明写了这条取舍）。
        // 现在拿"上传人的可见部门"填它是能自圆其说的，但一旦它开始参与过滤，
        // 这个值就是错的 —— 它应该表示"能读这个库的部门集合"，
        // 而 kb_info 没有 dept_id 列，这个集合目前算不出来。
        req.setAclDeptIds(toStrings(permissionService.accessibleDeptIds(current)));
        req.setChunkSize(kb.chunkSize());
        req.setChunkOverlap(kb.chunkOverlap());
        req.setIndexVersion(doc.getIndexVersion());
        req.setCallbackUrl(CALLBACK_PATH);
        return req;
    }

    private static List<String> toStrings(List<Long> ids) {
        return ids.stream().map(String::valueOf).toList();
    }

    /** {@code file_type} → MIME。认不出的给二进制流，不兜底成 text/plain（理由见方法体） */
    private static String contentTypeOf(String fileType) {
        String mime = FILE_TYPE_TO_MIME.get(fileType);
        // 兜底成 application/octet-stream：浏览器会按 Content-Disposition 的文件名去存盘。
        // 兜底成 text/plain 的话，一个陌生的 file_type 会让 PDF 以纯文本内联打开，
        // 满屏乱码 —— 那比"下载一个未知类型的文件"糟得多。
        return mime == null ? MediaType.APPLICATION_OCTET_STREAM_VALUE : mime;
    }

    /* ---------------- 在线预览：把文件变成"能直接读的文字" ---------------- */

    private TextPreview extractPreviewText(String ossKey, String type) {
        try (InputStream in = storage.open(ossKey)) {
            return "docx".equals(type) ? extractDocxText(in) : readPlainText(in);
        } catch (IOException e) {
            log.error("预览读取失败 ossKey={} type={}", ossKey, type, e);
            throw new BizException(ResultCode.STORAGE_ERROR, "读取原始文件失败，请稍后重试或下载查看");
        }
    }

    /** txt / md：按 UTF-8 读，超长截断。BOM 要剥掉，否则第一行会多一个不可见字符 */
    private static TextPreview readPlainText(InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(PREVIEW_MAX_BYTES + 1);
        boolean truncated = bytes.length > PREVIEW_MAX_BYTES;
        if (truncated) {
            bytes = Arrays.copyOf(bytes, PREVIEW_MAX_BYTES);
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        // Windows 上写的 txt 是 CRLF。浏览器虽然也认，但保留 \r 会让
        // “字符数”比用户看到的行数多算一份，统一成 LF。
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        if (text.length() > PREVIEW_MAX_CHARS) {
            text = text.substring(0, PREVIEW_MAX_CHARS);
            truncated = true;
        }
        return new TextPreview(text, truncated);
    }

    /**
     * docx：从 {@code word/document.xml} 里剥出文字。
     *
     * <p>只做"段落 / 换行 / 制表符"三件事，不还原字号、颜色、表格边框 ——
     * 预览要的是"内容对不对"，不是"和 Word 一模一样"。
     * 读不到 {@code word/document.xml} 说明这不是标准 docx（或文件损坏），
     * 明确报 30004 让用户下载查看，而不是返回一份空文本。
     */
    private static TextPreview extractDocxText(InputStream in) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!"word/document.xml".equals(entry.getName())) {
                    continue;
                }
                byte[] xmlBytes = zip.readNBytes(PREVIEW_MAX_BYTES + 1);
                boolean truncated = xmlBytes.length > PREVIEW_MAX_BYTES;
                if (truncated) {
                    xmlBytes = Arrays.copyOf(xmlBytes, PREVIEW_MAX_BYTES);
                }
                String text = docxXmlToText(new String(xmlBytes, StandardCharsets.UTF_8));
                if (text.length() > PREVIEW_MAX_CHARS) {
                    text = text.substring(0, PREVIEW_MAX_CHARS);
                    truncated = true;
                }
                return new TextPreview(text, truncated);
            }
        }
        throw new BizException(ResultCode.DOC_PARSE_FAILED,
                "这个 .docx 里找不到正文（可能不是标准 Word 文档），请下载查看");
    }

    /**
     * 把 {@code word/document.xml} 变成纯文本。
     *
     * <p>先处理结构标签（段落 / 换行 / 制表），再统一剥掉所有标签 ——
     * 顺序反了的话 {@code </w:p>} 会被当成普通标签一起消失，所有段落会粘成一行。
     * 实体（{@code &amp;lt;}/{@code &amp;#10;} 等）最后还原，避免"还原出来的 &lt;"
     * 被下一步的剥标签误伤。
     */
    private static String docxXmlToText(String xml) {
        String s = xml
                // Word 存出来的 document.xml 通常没有缩进；但手工生成 / 美化过的
                // docx 会在块级标签前留缩进，那些空白会被当成正文。只删“块级标签前”
                // 的空白，<w:t> 里面的空格（xml:space="preserve"）不碰。
                .replaceAll("\\s+(?=<w:(?:p|r|t|tr|tc|tbl|body|sectPr)\\b)", "")
                .replaceAll("(?s)<w:tab[^>]*/>", "\t")
                .replaceAll("(?s)<w:br[^>]*/>", "\n")
                .replaceAll("(?s)</w:p>", "\n")
                .replaceAll("(?s)</w:tr>", "\n")
                .replaceAll("(?s)</w:tc>", "\t")
                .replaceAll("(?s)<[^>]*>", "");
        s = unescapeXml(s);
        return s.replaceAll("[ \\t]+\\n", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }

    private static String unescapeXml(String s) {
        if (s.indexOf('&') < 0) {
            return s;
        }
        Matcher m = XML_ENTITY.matcher(s);
        StringBuilder out = new StringBuilder(s.length());
        while (m.find()) {
            int codePoint;
            try {
                codePoint = m.group(1).isEmpty()
                        ? Integer.parseInt(m.group(2), 10)
                        : Integer.parseInt(m.group(2), 16);
            } catch (NumberFormatException e) {
                continue;
            }
            String replacement = Character.isValidCodePoint(codePoint)
                    ? new String(Character.toChars(codePoint))
                    : "";
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        // &amp; 必须最后换：先换它会把 &amp;lt; 变成 &lt;，再被下一行换成 <
        return out.toString()
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    /** 预览正文 + 是否截断。私有载体，不序列化 */
    private record TextPreview(String text, boolean truncated) {
    }

    /** 补偿删文件。失败只记日志，绝不往外抛 —— 调用方马上要抛的是**原始**失败原因 */
    private void deleteQuietly(String ossKey, String scene) {
        try {
            storage.delete(ossKey);
        } catch (RuntimeException e) {
            log.error("补偿删除文件失败 scene={} ossKey={} —— 该文件可能成为孤儿，需要人工清理",
                    scene, ossKey, e);
        }
    }

    /**
     * 补偿删除刚插的那行文档记录（逻辑删除）。
     *
     * <p>用逻辑删除而不是物理删除：留下 {@code deleted = 1} 的痕迹是有用的 ——
     * 用户说"我明明传了"的时候，能查到它确实来过、以及当时没有 {@code oss_key} 之外的问题。
     * 代价是表里会攒一些 {@code deleted = 1} 的行，对一个只增不删的元数据表来说可以忽略。
     */
    private void rollbackDoc(Long docId) {
        try {
            kbDocMapper.deleteById(docId);
        } catch (RuntimeException e) {
            log.error("补偿删除文档记录失败 docId={} —— 该记录会停在 PENDING 且无人处理", docId, e);
        }
    }

    /**
     * 取上传人的部门；没有部门就**拒绝上传**。
     *
     * <p>为什么不"兜底成根部门"或"留空"：
     * <ul>
     *   <li>留空 → kb-ai 的 {@code /ai/ingest} 直接 400（它把 {@code deptId} 列为必填，
     *       理由同样是"缺了就没有权限字段"）；</li>
     *   <li>兜底成根部门 → 等于让这份文档对全公司可见，那是<b>往宽的方向猜</b>，属于泄漏。</li>
     * </ul>
     * 所以拒绝，并把"该怎么办"写进文案 —— 这是个管理员能修的问题，不该让用户干瞪眼。
     */
    private static long requireDeptId(LoginUser current) {
        Long deptId = current.deptId();
        if (deptId == null) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "当前账号没有所属部门，无法上传文档。切片需要部门归属才能参与检索过滤，"
                            + "请联系管理员为你的账号分配部门后重试。");
        }
        return deptId;
    }

    /**
     * 上传会话必须是<b>当前这个人</b>发起的。
     *
     * <p>这不是审计，是访问控制：{@code uploadId} 是路径参数，拿到它就能往那个会话里
     * 塞分片、甚至触发合并 —— 而合并出来的文档属于<b>建会话的那个人</b>（部门、上传者
     * 都来自会话）。不判归属的话，任何拿到一个 uploadId 的人都能往别人的文档里混进字节。
     *
     * <p>uploadId 是 UUID、猜不到，但"猜不到"从来不是权限模型 ——
     * 它会出现在日志、浏览器历史、截图里。用 {@code 10003} 而不是 {@code 10004}：
     * 会话确实存在，只是不属于你，这与全站其它越权的口径一致。
     *
     * <p>为什么不用"MD5 相同就允许"之类的宽松判据：合并出来的文档只有一个主人，
     * 而两个用户各自的 {@code deptId} 可能不同 —— 让 B 去合并 A 的会话，
     * 等于让 A 的文档落进 B 的部门可见范围。
     */
    private static void requireSessionOwner(UploadStaging.Session session, LoginUser current) {
        if (!Objects.equals(current.id(), session.uploadedBy())) {
            throw new BizException(ResultCode.FORBIDDEN, "这个上传会话属于其他用户，无法继续");
        }
    }

    /**
     * 第 {@code partNumber} 片应有的字节数。**最后一片通常小于 chunkSize**。
     *
     * <p>算错这一片是分片上传最经典的 bug：按 {@code chunkSize} 要求最后一片，
     * 客户端永远凑不够（它只有 {@code fileSize % chunkSize} 那么多字节），
     * 表现成"文件传完但永远合并不了"。
     */
    private static long expectedPartSize(UploadStaging.Session session, int partNumber) {
        if (partNumber < session.chunkTotal()) {
            return session.chunkSize();
        }
        return session.fileSize() - (long) (session.chunkTotal() - 1) * session.chunkSize();
    }

    /**
     * 规范 {@code fileMd5}：必须存在、32 位十六进制、统一小写。
     *
     * <p>不校验就存下去的话，一次 {@code complete} 的比对必然失败，而错误信息会变成
     * "MD5 不符（可能传输损坏）"—— 把"前端算错了值"误导成"网络有问题"。
     */
    private static String normalizeMd5(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new BizException(ResultCode.PARAM_INVALID, "缺少 fileMd5（整文件 MD5）");
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (!MD5_HEX.matcher(value).matches()) {
            throw new BizException(ResultCode.PARAM_INVALID, "fileMd5 必须是 32 位十六进制字符串");
        }
        return value;
    }

    private static final java.util.regex.Pattern MD5_HEX =
            java.util.regex.Pattern.compile("[0-9a-f]{32}");

    private static MessageDigest newMd5() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            // MD5 是 JCA 规定必须提供的算法之一。拿不到说明 JRE 被裁剪过，
            // 这不是"运行时偶发"，而是部署环境本身有问题，直接抛。
            throw new IllegalStateException("当前 JRE 不提供 MD5 摘要算法", e);
        }
    }
}
