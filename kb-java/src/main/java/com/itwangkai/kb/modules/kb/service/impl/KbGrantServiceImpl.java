package com.itwangkai.kb.modules.kb.service.impl;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.modules.kb.convert.KbConverter;
import com.itwangkai.kb.modules.kb.dto.AuthorizeReq;
import com.itwangkai.kb.modules.kb.dto.AuthorizeResultVO;
import com.itwangkai.kb.modules.kb.dto.GrantFailedItem;
import com.itwangkai.kb.modules.kb.dto.GrantItemReq;
import com.itwangkai.kb.modules.kb.dto.KbGrantQuery;
import com.itwangkai.kb.modules.kb.dto.KbGrantRow;
import com.itwangkai.kb.modules.kb.dto.KbGrantVO;
import com.itwangkai.kb.modules.kb.entity.KbGrant;
import com.itwangkai.kb.modules.kb.mapper.KbGrantMapper;
import com.itwangkai.kb.modules.kb.mapper.KbInfoMapper;
import com.itwangkai.kb.modules.kb.service.KbGrantService;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import com.itwangkai.kb.modules.user.service.DeptService;
import com.itwangkai.kb.modules.user.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 授权服务实现（文档 §3.4）。
 *
 * <p><b>三条业务决定，都是先定下来再写代码的</b>（2026-10-13 与用户确认）：
 *
 * <ol>
 *   <li><b>重复授权一律 20003，不做 upsert。</b> 判定口径是"同一主体"
 *       （{@code kbId + subjectType + subjectId} 相同），<b>不看 permLevel</b>
 *       —— 也就是说把某个部门从 READ 提到 WRITE，不能用"再授一次"来完成，
 *       得先取消（§3.4.3）再用新的级别授一次，或者用 {@code replace=true} 整批覆盖。
 *       这是照文档 §3.4.1「已存在的主体返回 20003」来的。换成 upsert 会让
 *       "部分成功"的语义变得难以解释（同一条 grants 里两次出现同一个主体算什么？），
 *       而 20003 的语义一眼就能说清。</li>
 *   <li><b>{@code Idempotency-Key} 这一版不生效。</b> 文档 §3.4.1 说"支持"，
 *       但要真做需要一张幂等表（key + 请求指纹 + 响应快照 + 过期清理）或 Redis，
 *       本机没有 Redis。它和授权逻辑本身是正交的基础设施，硬塞在这一步里会让
 *       这个提交同时改两件事、且幂等表的过期策略没法验证。现在只把请求头记进日志，
 *       让"重试了两次"这种事在日志里看得见；<b>接口不保证幂等</b>，
 *       重复提交同一批，第一次成功、第二次全是 20003。</li>
 *   <li><b>授权列表只要该库 READ 就能看</b>（照文档 §3.4.2）。副作用是 INTERNAL 库的
 *       授权名单对全体登录用户可见 —— 这是"全公司可读"的自然推论，不额外收紧。
 *       已知的信息暴露面，记在这里免得以后当成 bug 来查。</li>
 * </ol>
 *
 * <p><b>为什么 {@code authorize} 上有 {@code @Transactional}</b>：一批 200 条里有几条
 * 落到数据库错误（比如连接断了），前面的插入必须一起回滚，否则留下一个"一半授权生效"
 * 的库，而调用方只看到一次失败、一定会重试，重试时前面那几条又变成 20003。
 * 注意业务上的"部分成功"（20003 / 20004）<b>不是异常</b>，它们在循环里被记进
 * {@code failedItems} 后继续，不会触发回滚 —— 这两件事必须分清。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbGrantServiceImpl implements KbGrantService {

    private final KbInfoMapper kbInfoMapper;
    private final KbGrantMapper kbGrantMapper;
    private final KbPermissionService permissionService;
    private final DeptService deptService;
    private final UserService userService;

    @Override
    @Transactional
    public AuthorizeResultVO authorize(Long kbId, AuthorizeReq req) {
        LoginUser current = UserContext.require();
        // 先判存在（10004）再判权限（10003），和 detail / update / delete 保持同一顺序。
        // 文档 §3.4.1 的失败清单里没列 10004，但"对不存在的库授权"报 10003
        // 会让人去查权限、查半天发现是 ID 写错了 —— 这里补上，属于把文档的空缺填了。
        requireExistingKb(kbId);
        permissionService.requireManage(current, kbId);

        boolean replace = Boolean.TRUE.equals(req.getReplace());
        // 文档 §3.4.1：includeSubDept 默认 true。null 和"没传"是同一个意思，统一成 true。
        boolean includeSubDept = !Boolean.FALSE.equals(req.getIncludeSubDept());

        if (replace) {
            int cleared = kbGrantMapper.logicDeleteByKbId(kbId);
            log.info("全量覆盖授权 kbId={} 先作废了 {} 条旧授权，操作者={}", kbId, cleared, current.id());
        }

        // 现有主体集合。**必须在 replace 的清空之后查** —— 否则刚作废的那些
        // 还会被当成"已存在"，整批新授权全变 20003，界面表现是"覆盖了个寂寞"。
        Set<String> taken = new HashSet<>();
        for (KbGrant existing : kbGrantMapper.selectActiveByKbId(kbId)) {
            taken.add(subjectKey(existing.getSubjectType(), existing.getSubjectId()));
        }

        // 第一遍：解析出数字 ID，顺手把要查的用户 ID 收齐。
        // 分成两遍是为了让"用户有没有"只查一次库 —— 逐条查的话 200 条就是 200 次往返。
        List<GrantItemReq> items = req.getGrants();
        List<ParsedItem> parsed = new ArrayList<>(items.size());
        Set<Long> subjectUserIds = new LinkedHashSet<>();
        for (GrantItemReq item : items) {
            ParsedItem p = parse(item);
            parsed.add(p);
            if (p.subjectId != null && KbGrant.SUBJECT_USER.equals(p.subjectType)) {
                subjectUserIds.add(p.subjectId);
            }
        }

        // 部门表本来就小、DeptServiceImpl 里是全量加载，直接整张取；
        // 用户只取本批涉及到的那些。
        Map<Long, String> deptNames = deptService.idToName();
        Map<Long, String> userNames = userService.idToName(subjectUserIds);

        // 第二遍：校验 → 插入。顺序与请求里的 grants 一致，failedItems 才对得上号。
        List<GrantFailedItem> failed = new ArrayList<>();
        int successCount = 0;
        for (ParsedItem p : parsed) {
            // 1) ID 本身不合法
            if (p.subjectId == null) {
                failed.add(new GrantFailedItem(p.rawSubjectId, ResultCode.PARAM_INVALID.getCode(),
                        "subjectId 不是合法的数字 ID：" + p.rawSubjectId));
                continue;
            }

            // 2) 主体存不存在（多态外键没法用数据库约束兜，只能这里查）
            if (!subjectExists(p, deptNames, userNames)) {
                String what = KbGrant.SUBJECT_DEPT.equals(p.subjectType) ? "部门不存在：" : "用户不存在或已被停用：";
                failed.add(new GrantFailedItem(p.rawSubjectId, ResultCode.GRANT_SUBJECT_INVALID.getCode(),
                        what + p.subjectId));
                continue;
            }

            // 3) 重复。同一批里出现两次同一个主体也算重复 —— taken 在插入成功后
            //    会立刻补上，所以"自己批内重复"和"库里已存在"走的是同一条分支。
            String key = subjectKey(p.subjectType, p.subjectId);
            if (!taken.add(key)) {
                failed.add(new GrantFailedItem(p.rawSubjectId, ResultCode.GRANT_DUPLICATE.getCode(),
                        "该主体已授权：" + subjectLabel(p, deptNames, userNames)
                                + "（要改级别请先取消该条授权，或用 replace=true 整批覆盖）"));
                continue;
            }

            KbGrant grant = new KbGrant();
            grant.setKbId(kbId);
            grant.setSubjectType(p.subjectType);
            grant.setSubjectId(p.subjectId);
            grant.setPermLevel(p.permLevel);
            // include_sub_dept 是 DEPT 专有的概念。USER 行上一律写 1（= DDL 默认值），
            // 不照抄请求里那个值 —— 否则库里会出现"用户授权写着 include_sub_dept = 0"
            // 这种看着像有含义、实际完全不参与判定的数据，将来一定有人被它误导。
            grant.setIncludeSubDept(KbGrant.SUBJECT_DEPT.equals(p.subjectType) && !includeSubDept ? 0 : 1);
            grant.setGrantedBy(current.id());
            // 显式给时间，不依赖 DDL 的 DEFAULT CURRENT_TIMESTAMP，
            // 这样 H2 与 MySQL 行为一致，测试才有意义。
            grant.setGrantedAt(LocalDateTime.now());
            kbGrantMapper.insert(grant);

            successCount++;
        }

        log.info("批量授权 kbId={} replace={} includeSubDept={} 成功={} 失败={} 操作者={}",
                kbId, replace, includeSubDept, successCount, failed.size(), current.id());

        // 全失败也是 200 —— 这些是业务原因（重复/主体不存在），不是传输失败。
        // 前端拿 failedItems 逐条提示即可。
        return new AuthorizeResultVO(successCount, failed);
    }

    @Override
    public PageResult<KbGrantVO> page(Long kbId, KbGrantQuery query) {
        LoginUser current = UserContext.require();
        requireExistingKb(kbId);
        permissionService.requireRead(current, kbId);

        String subjectType = StringUtils.hasText(query.getSubjectType())
                ? query.getSubjectType().trim().toUpperCase()
                : null;

        long total = kbGrantMapper.countList(kbId, subjectType);
        int pageNum = query.getPageNum();
        int pageSize = query.getPageSize();
        if (total == 0) {
            // 不给 SQL 喂 OFFSET：空结果集是常态（新库一条授权都没有），
            // 让它少走一次查询，也顺手避免"offset 很大时还要扫一遍"。
            return PageResult.empty(pageNum, pageSize);
        }

        List<KbGrantRow> rows = kbGrantMapper.selectList(kbId, subjectType, pageSize, (pageNum - 1) * pageSize);

        // 主体名与授权人名。两类主体分别问各自的模块：
        // 部门走 DeptService 的全量表，用户只查本页涉及到的 ID。
        Map<Long, String> deptNames = deptService.idToName();
        Set<Long> userIds = new LinkedHashSet<>();
        for (KbGrantRow row : rows) {
            if (KbGrant.SUBJECT_USER.equals(row.getSubjectType())) {
                userIds.add(row.getSubjectId());
            }
            if (row.getGrantedBy() != null) {
                userIds.add(row.getGrantedBy());
            }
        }
        Map<Long, String> userNames = userService.idToName(userIds);

        List<KbGrantVO> list = rows.stream()
                .map(row -> KbConverter.toGrantVO(row, deptNames, userNames))
                .toList();

        // pageSize 回填实际值（即请求值）—— 这里的 LIMIT 是我们自己写死的入参，
        // 没经过 MyBatis-Plus 的 maxLimit，所以两者必然一致。
        return PageResult.of(list, total, pageNum, pageSize);
    }

    @Override
    @Transactional
    public void revoke(Long kbId, Long grantId) {
        LoginUser current = UserContext.require();
        requireExistingKb(kbId);
        permissionService.requireManage(current, kbId);

        // 按 kbId + grantId 两个条件删：只按 grantId 的话，
        // 能管 A 库的人拿 B 库的 grantId 就能删掉 B 库的授权。
        int updated = kbGrantMapper.logicDeleteById(kbId, grantId);
        if (updated == 0) {
            // 覆盖两种情况：该 grantId 根本不存在，或者它属于别的库，
            // 或者已经被取消过（deleted 已是 1）。对调用方来说都是"这儿没有这条"。
            throw new BizException(ResultCode.NOT_FOUND,
                    "该知识库下没有这条有效授权记录：" + grantId);
        }

        log.info("取消授权 kbId={} grantId={} 操作者={}", kbId, grantId, current.id());
    }

    // ------------------------------------------------------------------
    // 私有工具

    /** 库必须存在且未逻辑删除，否则 10004 */
    private void requireExistingKb(Long kbId) {
        if (kbInfoMapper.selectById(kbId) == null) {
            throw new BizException(ResultCode.NOT_FOUND, "知识库不存在：" + kbId);
        }
    }

    /**
     * 主体是否存在。
     *
     * <p><b>判据是"名字表里有没有这个 key"，不是"名字是不是 null"</b>。
     * 这两件事必须分开：{@code sys_user.nickname} 在表上是可空的
     * （V1 里写了 NOT NULL，但 H2 测试 schema 里是允许 NULL 的，两边不完全一致），
     * 用"名字为 null"当判据会把"存在但没有昵称的用户"误判成"用户不存在" ——
     * 那是个不报错、只是静默拒绝授权的 bug。
     *
     * <p>部门侧没有这个问题（{@code sys_dept.name} 两边都是 NOT NULL），
     * 但两个分支写成一样的形状，免得以后有人只改一处。
     */
    private boolean subjectExists(ParsedItem p, Map<Long, String> deptNames, Map<Long, String> userNames) {
        Map<Long, String> names = KbGrant.SUBJECT_DEPT.equals(p.subjectType) ? deptNames : userNames;
        return names.containsKey(p.subjectId);
    }

    /** 主体的展示名，只用于拼提示文案。查不到或昵称为空时退回 ID，保证文案里有个能认的东西 */
    private String subjectLabel(ParsedItem p, Map<Long, String> deptNames, Map<Long, String> userNames) {
        Map<Long, String> names = KbGrant.SUBJECT_DEPT.equals(p.subjectType) ? deptNames : userNames;
        String name = names.get(p.subjectId);
        return StringUtils.hasText(name) ? name : ("ID=" + p.subjectId);
    }

    /** 把请求项解析成带 {@code Long} ID 的中间形态；{@code subjectId} 为 null 表示解析失败 */
    private ParsedItem parse(GrantItemReq item) {
        ParsedItem p = new ParsedItem();
        p.rawSubjectId = item.getSubjectId().trim();
        p.subjectType = item.getSubjectType().trim().toUpperCase();
        p.permLevel = item.getPermLevel().trim().toUpperCase();
        try {
            // 不用 IdUtils.parseLong：它会抛 BizException，而这里要的恰恰是"不抛"，
            // 单条解析失败只记一条 failedItems，不该把整批打断。
            p.subjectId = Long.valueOf(p.rawSubjectId);
        } catch (NumberFormatException e) {
            p.subjectId = null;
        }
        return p;
    }

    private String subjectKey(String subjectType, Long subjectId) {
        return subjectType + "#" + subjectId;
    }

    /** 解析后的授权项。{@code subjectId} 为 null = 解析失败（原值留在 rawSubjectId 里回显） */
    private static final class ParsedItem {
        private String rawSubjectId;
        private String subjectType;
        private String permLevel;
        private Long subjectId;
    }
}
