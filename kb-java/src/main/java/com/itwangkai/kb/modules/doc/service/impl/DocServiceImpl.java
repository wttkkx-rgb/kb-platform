package com.itwangkai.kb.modules.doc.service.impl;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.enums.DocStatus;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.doc.convert.DocConverter;
import com.itwangkai.kb.modules.doc.dto.DocDetailRow;
import com.itwangkai.kb.modules.doc.dto.DocDetailVO;
import com.itwangkai.kb.modules.doc.dto.DocListRow;
import com.itwangkai.kb.modules.doc.dto.DocQuery;
import com.itwangkai.kb.modules.doc.dto.DocStatusRow;
import com.itwangkai.kb.modules.doc.dto.DocStatusSnapshot;
import com.itwangkai.kb.modules.doc.dto.DocStatusVO;
import com.itwangkai.kb.modules.doc.dto.DocVO;
import com.itwangkai.kb.modules.doc.dto.ReindexVO;
import com.itwangkai.kb.modules.doc.mapper.KbDocMapper;
import com.itwangkai.kb.modules.doc.service.DocService;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import com.itwangkai.kb.modules.user.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
 * <p><b>3. 重建索引（{@code reindex}）只完成了元数据侧那一半。</b>
 * 见 {@link #reindex} 里的 WARN —— 这一点绝不能让人误以为"点了就真的会重建"。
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

    private final KbDocMapper kbDocMapper;
    private final KbPermissionService permissionService;
    private final UserService userService;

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

        // 先删切片再删文档，与 KbServiceImpl#delete 同一个顺序、同一个理由：
        // 中途失败时留下的是"文档在、切片没了"，重跑一次就能收敛；
        // 反过来会留下"切片在、文档没了"，那些切片永远不会再被任何查询引用到。
        int segDeleted = kbDocMapper.deleteSegmentsByDocId(id);
        // 逻辑删除本行。MyBatis-Plus 的 deleteById 会按逻辑删除配置生成 UPDATE ... SET deleted = 1
        kbDocMapper.deleteById(id);

        log.info("删除文档 id={} kbId={} 切片元数据={} 行 操作者={}",
                id, row.getKbId(), segDeleted, current.id());

        // 【必须说清楚，不要让人以为已经删干净了】§3.5.8 的语义包含"投递删向量任务 + 异步删 OSS 对象"，
        // 这两步现在都做不到：infra/oss 与 kb-ai 都还没接入。
        // 打一条 WARN 把"没做的那部分"显式记下来 —— 否则日志里一句"删除成功"，
        // 事后排查"为什么还能检索到这份文档的内容""为什么对象存储还占着空间"会毫无线索。
        log.warn("文档 {} 的数据库记录已清理，但**对象存储文件未删除、Python 侧向量未清理**"
                + "（infra/oss 与 kb-ai 均未接入）。接入后需要回来补这两步，"
                + "或写一个补偿任务把历史遗留清掉。", id);
    }

    @Override
    @Transactional
    public ReindexVO reindex(Long id) {
        LoginUser current = UserContext.require();
        DocStatusRow row = requireRow(id);
        permissionService.requireWrite(current, row.getKbId());

        guardNotBusy(row, "重建索引");

        int currentVersion = row.getIndexVersion() == null ? DEFAULT_INDEX_VERSION : row.getIndexVersion();
        int newVersion = currentVersion + 1;

        // 条件更新（status + index_version 做乐观锁）。返回 0 行 = 在"读出来"和"写回去"之间
        // 状态已经被改走了，对方很可能就是另一个并发到达的重建请求或一条回调。
        int updated = kbDocMapper.resetForReindex(
                id, row.getStatus(), row.getIndexVersion(), newVersion, DocStatus.PENDING.name());
        if (updated == 0) {
            log.warn("重建索引的条件更新落空（并发改动）docId={} 期望状态={} 期望版本={}",
                    id, row.getStatus(), row.getIndexVersion());
            throw new BizException(ResultCode.DOC_STATUS_ILLEGAL,
                    "文档状态刚刚被改变，请刷新后重试");
        }

        int segDeleted = kbDocMapper.deleteSegmentsByDocId(id);

        log.info("重建索引（元数据侧）docId={} kbId={} 版本 {} -> {} 清掉旧切片元数据 {} 行 操作者={}",
                id, row.getKbId(), currentVersion, newVersion, segDeleted, current.id());

        // 【本接口最重要的一条日志】§3.5.9 的语义是"先按 doc_id 删除旧向量再写入新向量"，
        // 而"投递解析任务"这一步现在做不到 —— infra/mq 没建、kb-ai 没建、连 OSS 都没有
        // （投递要用 fileUrl，那是 OSS 预签名地址）。
        // 所以文档会**停在 PENDING 且没有任何人在处理它**，直到投递链路接上。
        // 这不是"暂时的小瑕疵"：一个停在 PENDING 的文档在前端看起来就是"正在解析"，
        // 不把这件事说清楚，排查的人会一直去 Python 侧找一个根本不存在的问题。
        log.warn("重建索引**没有投递解析任务**（infra/mq 与 infra/oss 均未接入，待定项 ⑩）："
                + "docId={} 已被置为 {} / 版本 {}，但不会有任何服务来处理它。"
                + "投递链路接上之后，这里要补一次 AiClient.ingest 调用。", id, DocStatus.PENDING, newVersion);

        return new ReindexVO(DocConverter.str(id), DocStatus.PENDING.name(), newVersion);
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
}
