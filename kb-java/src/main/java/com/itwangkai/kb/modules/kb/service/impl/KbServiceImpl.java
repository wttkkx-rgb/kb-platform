package com.itwangkai.kb.modules.kb.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.modules.kb.convert.KbConverter;
import com.itwangkai.kb.modules.kb.dto.KbCreateReq;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import com.itwangkai.kb.modules.kb.dto.KbListRow;
import com.itwangkai.kb.modules.kb.dto.KbQuery;
import com.itwangkai.kb.modules.kb.dto.KbUpdateReq;
import com.itwangkai.kb.modules.kb.dto.KbUpdateVO;
import com.itwangkai.kb.modules.kb.dto.KbVO;
import com.itwangkai.kb.modules.kb.entity.KbInfo;
import com.itwangkai.kb.modules.kb.mapper.KbGrantMapper;
import com.itwangkai.kb.modules.kb.mapper.KbInfoMapper;
import com.itwangkai.kb.modules.kb.service.KbService;
import com.itwangkai.kb.modules.kb.support.KbCodes;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

/**
 * 知识库服务实现（文档 §3.3.1 ~ §3.3.5）。
 *
 * <p><b>§3.3.6 的统计看板没有在这里实现</b>，因为它有一个真实的缺口（2026-10-12 核实）：
 *
 * <p>§3.3.6 要求 {@code hitRate} / {@code rejectRate} / {@code avgLatencyMs} /
 * {@code p95LatencyMs} / {@code trend} / {@code topQueries} 都出自检索日志
 * （{@code ai_retrieval_log}），并且支持按 {@code kbId} 过滤
 * （"不传统计全部可见知识库"）。但 <b>{@code ai_retrieval_log} 表里没有 {@code kb_id} 列</b>
 * —— 它的字段只有 {@code trace_id / session_id / message_id / question / hit / rejected /
 * top_score / segment_ids / latency_ms / created_at}。
 *
 * <p>用 {@code segment_ids}（JSON）反查 {@code kb_doc} 是行不通的：
 * 那样只能算上"有召回的提问"，而 <b>没召回的提问（{@code hit = 0}）一条都关联不上</b>
 * —— 而拒答率恰恰是拿这些算的。分子分母口径不一致，算出来的拒答率会系统性偏低，
 * 比"没有这个功能"更糟：它会给出一个看起来很正常、实则错误的数字。
 *
 * <p>所以统计接口要落地，先得决定 {@code ai_retrieval_log} 怎么带 {@code kb_id}
 * （加一列、还是让 Python 侧每条日志只对应一个库）。这个决定涉及跨服务契约，
 * 不适合在写 CRUD 的时候顺手定，等问答链路（§3.6）一起处理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbServiceImpl implements KbService {

    /** 自动生成 code 时的最大重试次数，见 {@link KbCodes} 的说明 */
    private static final int CODE_RETRY = 5;

    private static final int DEFAULT_CHUNK_SIZE = 500;
    private static final int DEFAULT_CHUNK_OVERLAP = 75;

    private final KbInfoMapper kbInfoMapper;
    private final KbGrantMapper kbGrantMapper;
    private final KbPermissionService permissionService;

    @Override
    @Transactional
    public Long create(KbCreateReq req) {
        LoginUser current = UserContext.require();
        String name = req.getName().trim();

        // 名称唯一。文档写的是"同租户唯一"，而本系统没有租户维度，所以等价于全局唯一。
        // 注意这是**服务层**判重，表上 idx_name 不是唯一索引 —— 理由见 V1 里
        // 「唯一性靠服务层」那段：加了唯一索引后，逻辑删除的行也会参与唯一性判断，
        // 于是"建同名 → 删 → 再建"会第二次撞唯一键。
        if (existsName(name, null)) {
            throw new BizException(ResultCode.KB_NAME_DUPLICATE, "知识库名称已存在：" + name);
        }

        String code = KbCodes.normalize(req.getCode());
        if (code == null) {
            code = generateFreeCode();
        } else if (existsCode(code, null)) {
            // 这里刻意**不用** 20001：它的默认文案是"知识库名称已存在"，
            // 而冲突的是 code 不是名称，用它会让人去查错字段。
            throw new BizException(ResultCode.PARAM_INVALID, "code 已被占用：" + code);
        }

        KbInfo kb = new KbInfo();
        kb.setName(name);
        kb.setCode(code);
        kb.setDescription(trimToNull(req.getDescription()));
        kb.setVisibility(normalizeVisibility(req.getVisibility()));
        kb.setChunkSize(req.getChunkSize() == null ? DEFAULT_CHUNK_SIZE : req.getChunkSize());
        kb.setChunkOverlap(req.getChunkOverlap() == null ? DEFAULT_CHUNK_OVERLAP : req.getChunkOverlap());
        kb.setEmbeddingModel(trimToNull(req.getEmbeddingModel()));
        kb.setOwnerId(current.id());

        // 跨字段校验必须在**默认值补完之后**做：只传 chunkSize=200 时，
        // overlap 取默认 75（合法）；但如果先校验再补默认值，就会拿 null 去比，直接 NPE。
        guardChunkParams(kb.getChunkSize(), kb.getChunkOverlap());

        kbInfoMapper.insert(kb);
        log.info("新建知识库 id={} name={} code={} visibility={} ownerId={}",
                kb.getId(), name, code, kb.getVisibility(), current.id());
        return kb.getId();
    }

    @Override
    public PageResult<KbVO> page(KbQuery query) {
        LoginUser current = UserContext.require();
        List<Long> accessible = permissionService.accessibleKbIds(current);
        int pageNum = query.getPageNum();
        int pageSize = query.getPageSize();

        if (accessible.isEmpty()) {
            // 必须在这里短路：下面那条 SQL 用了 `id IN (...)`，
            // 空集合会拼出 `IN ()`，MySQL 直接语法错误。
            log.debug("用户无可访问知识库 userId={}", current.id());
            return PageResult.empty(pageNum, pageSize);
        }

        String keyword = trimToNull(query.getKeyword());
        String visibility = normalizeVisibilityOrNull(query.getVisibility());

        long total = kbInfoMapper.countList(accessible, keyword, visibility);
        if (total == 0) {
            return PageResult.of(List.of(), 0, pageNum, pageSize);
        }

        List<KbListRow> rows = kbInfoMapper.selectList(
                accessible, keyword, visibility, pageSize, (pageNum - 1) * pageSize);

        // 只查**这一页**的权限级别，不是全部 accessible 的。
        // 差别不是一点点：一个能看见 5000 个库的用户翻到第 1 页时，
        // 传全量就要拉 5000 行的授权回来，而真正要用的只有 10 行。
        List<Long> pageKbIds = rows.stream().map(KbListRow::getId).toList();
        Map<Long, String> levels = permissionService.effectiveLevels(current, pageKbIds);

        // levels 里查不到就交给 KbVO 留 null，前端按"无权限"处理（隐藏写操作按钮）。
        // 不在这里兜底成 READ：凭空补一个级别，等于替后端对用户做了一个权限承诺。
        List<KbVO> list = rows.stream()
                .map(row -> KbConverter.toVO(row, levels.get(row.getId())))
                .toList();
        log.debug("知识库列表 userId={} 可见={} 本页={} 带级别={}",
                current.id(), accessible.size(), rows.size(), levels.size());
        return PageResult.of(list, total, pageNum, pageSize);
    }

    @Override
    public KbDetailVO detail(Long id) {
        // 先判"存不存在"再判权限，顺序对应文档 §3.3.3 列的两个失败码。
        // 副作用是 10003 / 10004 的差别会告诉调用方"这个 ID 存在但你无权"，
        // 属于信息泄漏 —— 但这是文档设计的直接结果：它要求两个码分开。
        // 雪花 ID 不可枚举，现实风险很低，所以按文档实现，不擅自合并成一个码。
        KbListRow row = kbInfoMapper.selectRowById(id);
        if (row == null) {
            throw new BizException(ResultCode.NOT_FOUND, "知识库不存在：" + id);
        }
        permissionService.requireRead(UserContext.require(), id);
        return KbConverter.toDetailVO(row);
    }

    @Override
    @Transactional
    public KbUpdateVO update(Long id, KbUpdateReq req) {
        LoginUser current = UserContext.require();
        KbInfo kb = requireById(id);
        permissionService.requireManage(current, id);

        if (StringUtils.hasText(req.getName())) {
            String name = req.getName().trim();
            if (!name.equals(kb.getName())) {
                if (existsName(name, id)) {
                    throw new BizException(ResultCode.KB_NAME_DUPLICATE, "知识库名称已存在：" + name);
                }
                kb.setName(name);
            }
        }

        if (StringUtils.hasText(req.getCode())) {
            String code = req.getCode().trim();
            if (!code.equals(kb.getCode())) {
                if (existsCode(code, id)) {
                    throw new BizException(ResultCode.PARAM_INVALID, "code 已被占用：" + code);
                }
                kb.setCode(code);
            }
        }

        if (StringUtils.hasText(req.getDescription())) {
            kb.setDescription(req.getDescription().trim());
        }
        if (StringUtils.hasText(req.getVisibility())) {
            kb.setVisibility(normalizeVisibility(req.getVisibility()));
        }

        // 切片参数：只有"真的变了"才算，否则会出现"什么都没改也提示要重建索引"
        boolean slicingChanged = false;
        if (req.getChunkSize() != null && !req.getChunkSize().equals(kb.getChunkSize())) {
            kb.setChunkSize(req.getChunkSize());
            slicingChanged = true;
        }
        if (req.getChunkOverlap() != null && !req.getChunkOverlap().equals(kb.getChunkOverlap())) {
            kb.setChunkOverlap(req.getChunkOverlap());
            slicingChanged = true;
        }
        if (StringUtils.hasText(req.getEmbeddingModel())
                && !req.getEmbeddingModel().trim().equals(kb.getEmbeddingModel())) {
            kb.setEmbeddingModel(req.getEmbeddingModel().trim());
            slicingChanged = true;
        }

        // 用"合并之后"的值校验，不是用请求里的值：只改 chunkSize（不动 overlap）时，
        // 也必须拦住 overlap >= size 的组合。
        guardChunkParams(kb.getChunkSize(), kb.getChunkOverlap());

        kbInfoMapper.updateById(kb);

        // needReindex 还要看库里有没有文档，理由见 KbUpdateVO 的说明
        boolean hasDocs = kbInfoMapper.countDocs(id) > 0;
        boolean needReindex = slicingChanged && hasDocs;

        log.info("编辑知识库 id={} 切片参数变动={} 库内有文档={} needReindex={} 操作者={}",
                id, slicingChanged, hasDocs, needReindex, current.id());
        return new KbUpdateVO(needReindex);
    }

    @Override
    @Transactional
    public void delete(Long id, boolean force) {
        LoginUser current = UserContext.require();
        requireById(id);
        permissionService.requireManage(current, id);

        long docCount = kbInfoMapper.countDocs(id);
        if (docCount > 0 && !force) {
            throw new BizException(ResultCode.KB_HAS_DOCS,
                    "知识库下仍有 " + docCount + " 个文档，禁止删除；确认要一起删掉请传 force=true");
        }

        int segDeleted = 0;
        int docDeleted = 0;
        if (docCount > 0) {
            // 先删切片再删文档：万一中途失败，留下的是"文档在、切片没了"，
            // 重跑一次就能收敛；反过来会留下"切片在、文档没了"，
            // 那些切片永远不会再被任何查询引用到，只能靠人工清理。
            segDeleted = kbInfoMapper.deleteSegmentsByKbId(id);
            docDeleted = kbInfoMapper.logicDeleteDocsByKbId(id);
        }
        int grantDeleted = kbGrantMapper.logicDeleteByKbId(id);
        // 逻辑删除本行。MyBatis-Plus 的 deleteById 会按逻辑删除配置生成 UPDATE ... SET deleted = 1
        kbInfoMapper.deleteById(id);

        log.info("删除知识库 id={} force={} 文档={} 切片={} 授权={} 操作者={}",
                id, force, docDeleted, segDeleted, grantDeleted, current.id());

        // 【必须说清楚，不要让人以为已经删干净了】文档 §3.3.5 的 force 语义包含
        // 砍 OSS 文件和通知 Python 删向量，这两步现在都做不到：
        // 对象存储还没接入（infra/oss），kb-ai 也还没建。所以这里打一条 WARN，
        // 把"没做的那部分"显式记下来 —— 否则日志里一句"删除成功"，
        // 事后排查"为什么文件还占着空间""为什么向量库里还能检索到"会毫无线索。
        if (docCount > 0) {
            log.warn("知识库 {} 的数据库记录已清理，但**对象存储文件未删除、Python 侧向量未清理**"
                    + "（infra/oss 与 kb-ai 均未接入）。接入后需要回来补这两步，"
                    + "或写一个补偿任务把历史遗留清掉。", id);
        }
    }

    // ------------------------------------------------------------------
    // 下面都是私有工具。放到这里而不是散在各处，是为了让上面几个方法的
    // 主流程能一眼读完。

    /** 按 ID 取实体，不存在（或已逻辑删除）抛 10004 */
    private KbInfo requireById(Long id) {
        KbInfo kb = kbInfoMapper.selectById(id);
        if (kb == null) {
            throw new BizException(ResultCode.NOT_FOUND, "知识库不存在：" + id);
        }
        return kb;
    }

    /** 名称是否被占用。{@code excludeId} 非空时排除自己（编辑场景） */
    private boolean existsName(String name, Long excludeId) {
        LambdaQueryWrapper<KbInfo> wrapper = new LambdaQueryWrapper<KbInfo>()
                .eq(KbInfo::getName, name);
        if (excludeId != null) {
            wrapper.ne(KbInfo::getId, excludeId);
        }
        return kbInfoMapper.selectCount(wrapper) > 0;
    }

    /** code 是否被占用。说明同 {@link #existsName} */
    private boolean existsCode(String code, Long excludeId) {
        LambdaQueryWrapper<KbInfo> wrapper = new LambdaQueryWrapper<KbInfo>()
                .eq(KbInfo::getCode, code);
        if (excludeId != null) {
            wrapper.ne(KbInfo::getId, excludeId);
        }
        return kbInfoMapper.selectCount(wrapper) > 0;
    }

    /**
     * 生成一个没被占用的 code。撞了就换一个重试，连续 {@value #CODE_RETRY} 次都撞
     * 说明不是运气问题（比如随机源坏了），直接报错而不是继续转 ——
     * 无限重试会把一个明确的失败变成挂死的请求。
     */
    private String generateFreeCode() {
        for (int i = 0; i < CODE_RETRY; i++) {
            String candidate = KbCodes.generate();
            if (!existsCode(candidate, null)) {
                return candidate;
            }
            log.warn("自动生成的 code 撞了，重试：{}（第 {} 次）", candidate, i + 1);
        }
        throw new BizException(ResultCode.SYSTEM_ERROR,
                "自动生成知识库标识连续失败 " + CODE_RETRY + " 次，请指定 code 后重试");
    }

    /**
     * 切片参数的大小关系校验。
     *
     * <p>这条<b>必须</b>在服务层做，注解做不了（要跨两个字段比）。而它不能不做：
     * 重叠长度 ≥ 切片长度时，按窗口切片取不出任何有效片段 ——
     * 表现会是在 Python 侧死循环或者返回空结果，报错点离真正的原因很远。
     */
    private void guardChunkParams(Integer chunkSize, Integer chunkOverlap) {
        if (chunkSize == null || chunkOverlap == null) {
            return;
        }
        if (chunkOverlap >= chunkSize) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "chunkOverlap(" + chunkOverlap + ") 必须小于 chunkSize(" + chunkSize + ")");
        }
        if (chunkSize < KbInfo.CHUNK_SIZE_MIN || chunkSize > KbInfo.CHUNK_SIZE_MAX) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "chunkSize 需在 " + KbInfo.CHUNK_SIZE_MIN + "~" + KbInfo.CHUNK_SIZE_MAX + " 之间");
        }
    }

    /** 新建时的可见性归一：空白（含 null）→ PRIVATE */
    private String normalizeVisibility(String raw) {
        String v = normalizeVisibilityOrNull(raw);
        return v == null ? KbInfo.VISIBILITY_PRIVATE : v;
    }

    /** 空白 → null（表示"没传"）。用于查询条件与编辑入参，语义是"不过滤/不修改" */
    private String normalizeVisibilityOrNull(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String v = raw.trim().toUpperCase();
        if (!KbInfo.VISIBILITY_PRIVATE.equals(v) && !KbInfo.VISIBILITY_INTERNAL.equals(v)) {
            throw new BizException(ResultCode.PARAM_INVALID, "visibility 只能是 PRIVATE 或 INTERNAL");
        }
        return v;
    }

    private String trimToNull(String raw) {
        return StringUtils.hasText(raw) ? raw.trim() : null;
    }
}
