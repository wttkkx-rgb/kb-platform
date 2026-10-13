package com.itwangkai.kb.modules.user.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.itwangkai.kb.common.context.LoginUser;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.user.convert.UserConverter;
import com.itwangkai.kb.modules.user.dto.ResetPasswordReq;
import com.itwangkai.kb.modules.user.dto.UserCreateReq;
import com.itwangkai.kb.modules.user.dto.UserQuery;
import com.itwangkai.kb.modules.user.dto.UserUpdateReq;
import com.itwangkai.kb.modules.user.dto.UserVO;
import com.itwangkai.kb.modules.user.entity.SysUser;
import com.itwangkai.kb.modules.user.mapper.SysDeptMapper;
import com.itwangkai.kb.modules.user.mapper.SysUserMapper;
import com.itwangkai.kb.modules.user.service.DeptService;
import com.itwangkai.kb.modules.user.service.UserService;
import com.itwangkai.kb.security.TokenBlacklist;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户服务实现。
 *
 * <p>一个需要说清楚的设计判断：<b>禁用用户只改 {@code status}，不动 {@code deleted}</b>。
 *
 * <p>文档 §3.2.6 写的是"逻辑删除 + 踢下线"，但 §3.2.3 的用户列表又提供了
 * {@code status}（1 启用 / 0 禁用）筛选 —— 如果禁用真的把 {@code deleted} 置 1，
 * 这些用户就会被 MyBatis-Plus 的全局逻辑删除过滤掉，{@code status=0} 这个筛选条件
 * 永远查不到任何人，两个接口互相矛盾。
 *
 * <p>所以这里按"两个字段各管一件事"来落：
 * <ul>
 *   <li>{@code status}：账号是否可登录（停用/启用），<b>禁用走它</b>，行仍然可见、可重新启用</li>
 *   <li>{@code deleted}：这行记录是否还存在，留给将来"真删"的场景，当前接口不会用到</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private final SysUserMapper userMapper;
    private final SysDeptMapper deptMapper;
    private final DeptService deptService;
    private final PasswordEncoder passwordEncoder;
    private final TokenBlacklist tokenBlacklist;

    @Override
    public PageResult<UserVO> page(UserQuery query) {
        LambdaQueryWrapper<SysUser> wrapper = new LambdaQueryWrapper<>();

        if (StringUtils.hasText(query.getKeyword())) {
            String keyword = query.getKeyword().trim();
            wrapper.and(w -> w.like(SysUser::getUsername, keyword)
                    .or().like(SysUser::getNickname, keyword));
        }
        if (StringUtils.hasText(query.getDeptId())) {
            Long deptId = IdUtils.parseLong(query.getDeptId(), "部门");
            Set<Long> scope = deptService.selfAndDescendantIds(deptId);
            if (scope.isEmpty()) {
                return PageResult.empty(query.getPageNum(), query.getPageSize());
            }
            wrapper.in(SysUser::getDeptId, scope);
        }
        if (query.getStatus() != null) {
            wrapper.eq(SysUser::getStatus, query.getStatus());
        }
        wrapper.orderByDesc(SysUser::getCreatedAt).orderByDesc(SysUser::getId);

        Page<SysUser> page = new Page<>(query.getPageNum(), query.getPageSize());
        Page<SysUser> result = userMapper.selectPage(page, wrapper);

        Map<Long, String> deptNames = deptService.idToName();
        List<UserVO> list = result.getRecords().stream()
                .map(u -> UserConverter.toVO(u, deptNames.get(u.getDeptId())))
                .toList();

        // 【重要】pageSize 回填 result.getSize()（实际值），不是请求里的原值。
        // MyBatis-Plus 的 maxLimit 超限时会把每页条数静默改小，回填原值会出现
        // "返回 500 条、却写着 pageSize=1000" 这种谁也看不出来的假象。
        return PageResult.of(list, result.getTotal(), result.getCurrent(), result.getSize());
    }

    @Override
    @Transactional
    public Long create(UserCreateReq req) {
        String username = req.getUsername().trim();
        if (existsUsername(username)) {
            throw new BizException(ResultCode.PARAM_INVALID, "登录名已存在：" + username);
        }
        Long deptId = IdUtils.parseLong(req.getDeptId(), "所属部门");
        if (deptMapper.selectById(deptId) == null) {
            throw new BizException(ResultCode.GRANT_SUBJECT_INVALID, "部门不存在：" + deptId);
        }

        SysUser user = new SysUser();
        user.setUsername(username);
        // BCrypt 哈希落库，永不存明文。文档 §3.1.1
        user.setPassword(passwordEncoder.encode(req.getPassword()));
        user.setNickname(req.getNickname().trim());
        user.setDeptId(deptId);
        // 不传或传空数组都表示"用默认角色" —— 语义上等价，不用区分
        user.setRoles(UserConverter.joinRoles(req.getRoles()));
        user.setStatus(SysUser.STATUS_ENABLED);
        userMapper.insert(user);

        log.info("新建用户 id={} username={} deptId={} roles={}",
                user.getId(), username, deptId, user.getRoles());
        return user.getId();
    }

    @Override
    @Transactional
    public void update(Long id, UserUpdateReq req) {
        SysUser user = requireById(id);
        boolean needRelogin = false;

        if (req.getNickname() != null && !req.getNickname().isBlank()) {
            user.setNickname(req.getNickname().trim());
        }

        if (req.getDeptId() != null && !req.getDeptId().isBlank()) {
            Long deptId = IdUtils.parseLong(req.getDeptId(), "所属部门");
            if (deptMapper.selectById(deptId) == null) {
                throw new BizException(ResultCode.GRANT_SUBJECT_INVALID, "部门不存在：" + deptId);
            }
            if (!deptId.equals(user.getDeptId())) {
                // 文档 §3.2.5 的提醒：deptId 是权限过滤的唯一输入，改了它可检索范围立刻变。
                // 但已签发的 JWT 里存的是**旧** deptId，所以必须把旧 token 作废，
                // 否则被调离部门的用户在 token 过期前仍按旧部门检索 —— 越权窗口。
                needRelogin = true;
                user.setDeptId(deptId);
            }
        }

        if (req.getRoles() != null) {
            String newRoles = UserConverter.joinRoles(req.getRoles());
            if (!newRoles.equals(user.getRoles())) {
                needRelogin = true;
                user.setRoles(newRoles);
            }
        }

        if (req.getStatus() != null) {
            int status = req.getStatus();
            if (status == SysUser.STATUS_DISABLED) {
                guardNotSelf(id, "禁用");
                user.setStatus(SysUser.STATUS_DISABLED);
                needRelogin = true;
            } else {
                user.setStatus(SysUser.STATUS_ENABLED);
            }
        }

        userMapper.updateById(user);

        if (needRelogin) {
            // 角色/部门/状态变了 → 旧 token 里的信息已过时，强制重新登录
            tokenBlacklist.revokeAllTokensOf(id);
        }
        if (req.getStatus() != null && req.getStatus() == SysUser.STATUS_ENABLED) {
            // 重新启用时要解除作废，否则他登不进来（见 TokenBlacklist#restoreTokens 的说明）
            tokenBlacklist.restoreTokens(id);
        }

        log.info("编辑用户 id={} deptId={} roles={} status={} 需重新登录={}",
                id, user.getDeptId(), user.getRoles(), user.getStatus(), needRelogin);
    }

    @Override
    @Transactional
    public void disable(Long id) {
        guardNotSelf(id, "禁用");
        SysUser user = requireById(id);
        if (user.getStatus() != null && user.getStatus() == SysUser.STATUS_DISABLED) {
            return;   // 幂等：已禁用的再禁用一次不报错，也不重复刷日志
        }
        user.setStatus(SysUser.STATUS_DISABLED);
        userMapper.updateById(user);
        tokenBlacklist.revokeAllTokensOf(id);
        log.info("禁用用户 id={} username={}", id, user.getUsername());
    }

    @Override
    @Transactional
    public void resetPassword(Long id, ResetPasswordReq req) {
        // 不允许改自己 —— 这个接口不验原密码，允许改自己的话，
        // 一个偷到管理员 token 的人就能直接改掉管理员密码，把账号永久夺走。
        // 改自己必须走 PUT /api/auth/password（会验原密码）。
        if (isSelf(id)) {
            throw new BizException(ResultCode.PARAM_INVALID,
                    "该接口用于重置他人密码；改自己的密码请用 PUT /api/auth/password（需要验证原密码）");
        }

        SysUser user = requireById(id);
        user.setPassword(passwordEncoder.encode(req.getNewPassword()));
        userMapper.updateById(user);

        // 目标用户手上所有 token 立即失效，他必须用新密码重新登录。
        // 这也是"管理员重置密码"对账号主人的意义：正在用的会话会被踢掉，
        // 若密码是被别人改的，他会立刻发现登不上了 —— 比安静地改掉要好。
        tokenBlacklist.revokeAllTokensOf(id);

        log.info("管理员重置密码 targetId={} username={} 操作者={}",
                id, user.getUsername(), UserContext.currentUserId());
    }

    @Override
    public SysUser requireById(Long id) {
        SysUser user = userMapper.selectById(id);
        if (user == null) {
            throw new BizException(ResultCode.NOT_FOUND, "用户不存在：" + id);
        }
        return user;
    }

    @Override
    public Map<Long, String> idToName(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        // 只 select 两列：这个方法的调用方（授权列表）只要名字，
        // 把 password 之类的整行捞出来没有任何用处，还平白多传一遍数据。
        List<SysUser> users = userMapper.selectList(new LambdaQueryWrapper<SysUser>()
                .select(SysUser::getId, SysUser::getNickname)
                .in(SysUser::getId, ids));

        // 用 HashMap 而不是 Collectors.toMap：后者遇到 null 值会抛 NPE，
        // 而 nickname 在表上是可空的（V1 里 sys_user.nickname 允许 NULL）。
        Map<Long, String> names = new HashMap<>(users.size());
        for (SysUser user : users) {
            names.put(user.getId(), user.getNickname());
        }
        return names;
    }

    private boolean existsUsername(String username) {
        // 逻辑删除由全局配置自动附加 deleted = 0 —— 所以"删掉的名字"可以被重新使用。
        // 这也是为什么 V1 里没有给 username 加唯一索引：唯一索引会连软删行一起算，
        // 出现"看起来没有同名用户却插不进去"的怪现象。
        return userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, username)) > 0;
    }

    /**
     * 不允许把自己禁用。
     *
     * <p>不是为了"防误操作"这么简单：管理端接口都要 KB_ADMIN，如果唯一的那个管理员
     * 把自己禁了，就再没人能改回来 —— 只能去数据库里手工 UPDATE，接口层完全救不回来。
     */
    private void guardNotSelf(Long targetUserId, String action) {
        if (isSelf(targetUserId)) {
            throw new BizException(ResultCode.PARAM_INVALID, "不能" + action + "当前登录的自己");
        }
    }

    /** 目标是不是当前登录人自己。{@code UserContext} 由 {@code JwtAuthenticationFilter} 写入 */
    private boolean isSelf(Long userId) {
        LoginUser current = UserContext.get();
        return current != null && current.id() != null && current.id().equals(userId);
    }
}
