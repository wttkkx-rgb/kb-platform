package com.itwangkai.kb.modules.perm.service.impl;

import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.modules.perm.dto.KbPermLevelRow;
import com.itwangkai.kb.modules.perm.mapper.KbPermissionMapper;
import com.itwangkai.kb.modules.perm.service.KbPermissionService;
import com.itwangkai.kb.modules.user.service.DeptService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 可见性判定实现。
 *
 * <p>用两次查询而不是一条大 SQL：先去 {@link DeptService} 拿到用户部门的祖先链
 * （部门表很小、已在内存里建好索引），再把链交给 {@link KbPermissionMapper} 做一次
 * {@code EXISTS} 判定。这样"含子部门"的语义（严格祖先 + {@code include_sub_dept=1}）
 * 留在了 Java 侧的注释里，比埋在一条多条件 SQL 里好维护 ——
 * 那段规则实际上很容易理解错（见 XML 里的说明）。
 *
 * <p>注意这里<b>没有缓存</b>。文档 §3.4.3 明确「删除授权后检索层立即失效（无缓存脏读，
 * 检索时实时取授权集）」。加缓存就得处理失效，而授权变更本来就是低频操作，
 * 现阶段不值得为它引入一致性风险。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbPermissionServiceImpl implements KbPermissionService {

    /**
     * 三个级别名与 {@code INTERNAL}，本类<b>内部</b>的唯一真源 —— 下面的集合和排序表都由它们拼出来。
     *
     * <p><b>为什么用字面量而不是引用 {@code KbGrant.PERM_*} / {@code KbInfo.VISIBILITY_INTERNAL}</b>：
     * perm 是比 kb 更底层的判定层（kb 的 service 依赖 perm 的 service），
     * 让它反过来 import kb 的实体类方向不对 —— 那会让"权限判定独立于业务模块"这件事变模糊。
     * 代价是枚举值改名时这里不会跟着改，所以由 {@code PermLevelContractTest} 直接断言
     * 「这四个字面量与 KbGrant / KbInfo 的常量一致」来兜住，而不是靠人记得。
     */
    private static final String LEVEL_READ = "READ";
    private static final String LEVEL_WRITE = "WRITE";
    private static final String LEVEL_MANAGE = "MANAGE";
    private static final String VISIBILITY_INTERNAL = "INTERNAL";

    /**
     * 「READ 及以上」包含的级别。级别之间的包含关系在这里显式写出来，
     * 而不是在 SQL 里比字符串大小 —— 后者靠的是 'M' &gt; 'R' 这种字母顺序碰巧成立，
     * 换一个枚举值就崩，而且崩的方式是"权限悄悄变宽/变窄"，不报错。
     */
    private static final List<String> LEVELS_AT_LEAST_READ = List.of(LEVEL_READ, LEVEL_WRITE, LEVEL_MANAGE);

    /** 「MANAGE」：只有这一个级别算 */
    private static final List<String> LEVELS_MANAGE = List.of(LEVEL_MANAGE);

    /**
     * 「WRITE 及以上」：WRITE 与 MANAGE 两档，<b>INTERNAL 不算</b>。
     *
     * <p>为什么 INTERNAL 被排除：它给的是"全公司可读"，而这一档管的是写操作
     * （传文档 / 删文档 / 重建索引）。让它算进来的话，任何登录用户都能往 INTERNAL 库里
     * 塞文件、把别人传的文档删掉 —— 那已经不是权限放宽，是权限失效。
     */
    private static final List<String> LEVELS_AT_LEAST_WRITE = List.of(LEVEL_WRITE, LEVEL_MANAGE);

    /**
     * 三级的大小关系，数字越大越宽。**这是全项目唯一一处给级别排序的地方。**
     *
     * <p>为什么不直接比字符串：字母序里 {@code 'W'} &gt; {@code 'M'}，
     * 也就是 {@code WRITE > MANAGE} —— 用 {@code compareTo} 或者 SQL 的
     * {@code MAX(perm_level)} 会把 WRITE 当成更高的权限，而这只在
     * "同时被授了 WRITE 和 MANAGE" 时才暴露出来，是最难发现的一类 bug。
     * 用一个显式的数字映射，改枚举时测试会立刻发现不对。
     */
    private static final Map<String, Integer> LEVEL_RANK =
            Map.of(LEVEL_READ, 1, LEVEL_WRITE, 2, LEVEL_MANAGE, 3);

    private final KbPermissionMapper permissionMapper;
    private final DeptService deptService;

    @Override
    public List<Long> accessibleKbIds(LoginUser user) {
        if (user == null || user.id() == null) {
            return List.of();
        }
        // 部门为空的用户仍然可能通过"用户级授权""自己建的库""INTERNAL 库"拿到可见范围，
        // 所以这里不能因为 deptId 为空就直接返回空列表。
        List<Long> ancestorDeptIds = user.deptId() == null
                ? List.of()
                : deptService.ancestorIdsOf(user.deptId());

        List<Long> kbIds = permissionMapper.selectAccessibleKbIds(user.id(), user.deptId(), ancestorDeptIds);
        log.debug("可见库判定 userId={} deptId={} ancestorDepts={} -> {} 个库",
                user.id(), user.deptId(), ancestorDeptIds, kbIds.size());
        return kbIds;
    }

    @Override
    public List<Long> accessibleDeptIds(LoginUser user) {
        if (user == null || user.deptId() == null) {
            // 没有部门的用户：部门维度没有任何依据可给。返回空集合而不是"全部"，
            // 调用方必须据此短路（见接口注释）。
            return List.of();
        }
        List<Long> scope = new ArrayList<>();
        scope.add(user.deptId());                                   // 自身在前
        scope.addAll(deptService.ancestorIdsOf(user.deptId()));     // 祖先由近到远

        log.debug("可见部门判定 userId={} deptId={} -> {}", user.id(), user.deptId(), scope);
        return List.copyOf(scope);
    }

    @Override
    public boolean canRead(LoginUser user, Long kbId) {
        // INTERNAL 算 READ：这是它的定义（全公司可读）
        return hasPermission(user, kbId, LEVELS_AT_LEAST_READ, true);
    }

    @Override
    public boolean canManage(LoginUser user, Long kbId) {
        // INTERNAL **不算** MANAGE，见接口注释
        return hasPermission(user, kbId, LEVELS_MANAGE, false);
    }

    @Override
    public boolean canWrite(LoginUser user, Long kbId) {
        // INTERNAL **不算** WRITE，见 LEVELS_AT_LEAST_WRITE 的注释
        return hasPermission(user, kbId, LEVELS_AT_LEAST_WRITE, false);
    }

    @Override
    public Map<Long, String> effectiveLevels(LoginUser user, Collection<Long> kbIds) {
        if (user == null || user.id() == null || kbIds == null || kbIds.isEmpty()) {
            return Map.of();
        }
        // 去重：列表页传的是当前页的 ID，理论上不重复，但接口是公开的，
        // 重复的 ID 会让 `IN (...)` 多几个占位符、结果行数翻倍，白花力气。
        List<Long> ids = kbIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }

        List<Long> ancestorDeptIds = user.deptId() == null
                ? List.of()
                : deptService.ancestorIdsOf(user.deptId());

        List<KbPermLevelRow> rows = permissionMapper.selectPermLevels(
                user.id(), user.deptId(), ancestorDeptIds, ids);

        // 一个库可能有多行（用户授权 + 部门授权同时命中），取最高的一级。
        Map<Long, String> levels = new HashMap<>(ids.size());
        for (KbPermLevelRow row : rows) {
            String candidate = levelOf(row, user.id());
            if (candidate == null) {
                continue;   // 这一行没有任何权限依据（LEFT JOIN 的空行 / 未知级别）
            }
            String current = levels.get(row.getKbId());
            if (current == null || rank(candidate) > rank(current)) {
                levels.put(row.getKbId(), candidate);
            }
        }
        log.debug("有效级别判定 userId={} 请求 {} 个库 -> {} 个有权限",
                user.id(), ids.size(), levels.size());
        return levels;
    }

    /**
     * 单行能给出的级别，取不到返回 null。
     *
     * <p>三档的<b>先后顺序就是优先级</b>，不要调换：
     * <ol>
     *   <li><b>创建人 → MANAGE</b>。创建人对自己的库天然有全部权限，
     *       这也是"授权级别"之外的旁路（{@link #selectAccessibleKbIds} 里同理把 owner 算进可见范围）。</li>
     *   <li><b>命中我的授权 → 它写的级别</b>。这里不管库是不是 INTERNAL：
     *       一个给 INTERNAL 库授了 WRITE 的人，级别就是 WRITE 而不是被 INTERNAL 压到 READ。</li>
     *   <li><b>INTERNAL → READ</b>。INTERNAL 的语义是"全公司可读"，
     *       所以它只给 READ，<b>永远不给 MANAGE</b> —— 否则全公司都能改配置、删库。</li>
     * </ol>
     */
    private String levelOf(KbPermLevelRow row, Long userId) {
        if (userId.equals(row.getOwnerId())) {
            return LEVEL_MANAGE;
        }
        if (row.getPermLevel() != null) {
            if (!LEVEL_RANK.containsKey(row.getPermLevel())) {
                // 表上是 VARCHAR 不是 ENUM，理论上写得进来错值（手工改库/写入路径出 bug）。
                // 选择"忽略"而不是"当成 READ"：权限判定失败必须往收紧的方向走，
                // 给一个认不出来的级别补一个 READ，等于凭空多授一份权限。
                log.warn("kb_grant.perm_level 出现未知级别，按无效处理 kbId={} level={}",
                        row.getKbId(), row.getPermLevel());
                return null;
            }
            return row.getPermLevel();
        }
        return VISIBILITY_INTERNAL.equals(row.getVisibility()) ? LEVEL_READ : null;
    }

    private int rank(String level) {
        // 调用前已确认在表里（levelOf 挡住了未知值），这里只做兜底
        return LEVEL_RANK.getOrDefault(level, 0);
    }

    /**
     * 两个判定共用的取参 + 调用。抽出来是为了让"回环来源校验""部门祖先怎么算"
     * 这类容易写歪的步骤只有一处。
     */
    private boolean hasPermission(LoginUser user, Long kbId, List<String> levels, boolean includeInternal) {
        if (user == null || user.id() == null || kbId == null) {
            return false;
        }
        List<Long> ancestorDeptIds = user.deptId() == null
                ? List.of()
                : deptService.ancestorIdsOf(user.deptId());

        boolean allowed = permissionMapper.hasPermission(
                kbId, user.id(), user.deptId(), ancestorDeptIds, levels, includeInternal);
        log.debug("权限判定 userId={} kbId={} 需要={} 含INTERNAL={} -> {}",
                user.id(), kbId, levels, includeInternal, allowed);
        return allowed;
    }
}
