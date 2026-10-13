package com.itwangkai.kb.modules.user.service;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.modules.user.dto.ResetPasswordReq;
import com.itwangkai.kb.modules.user.dto.UserCreateReq;
import com.itwangkai.kb.modules.user.dto.UserQuery;
import com.itwangkai.kb.modules.user.dto.UserUpdateReq;
import com.itwangkai.kb.modules.user.dto.UserVO;
import com.itwangkai.kb.modules.user.entity.SysUser;

import java.util.Collection;
import java.util.Map;

/**
 * 用户服务。文档 §3.2.3 ~ §3.2.6。
 */
public interface UserService {

    /** 分页查询，{@code deptId} 过滤<b>含子部门</b>（文档 §3.2.3） */
    PageResult<UserVO> page(UserQuery query);

    /** 新建用户，返回新用户 ID */
    Long create(UserCreateReq req);

    /** 编辑用户，只更新传入的字段（文档 §3.2.5） */
    void update(Long id, UserUpdateReq req);

    /** 禁用用户（文档 §3.2.6）。不物理删除 */
    void disable(Long id);

    /**
     * 管理员重置<b>他人</b>密码（新增设计，文档里没有）。
     *
     * <p>成功后目标用户手上的 token 全部作废，他必须用新密码重新登录。
     * <b>不允许重置自己的密码</b>，否则一个偷到管理员 token 的人可以直接改掉
     * 管理员密码把账号永久夺走；改自己要走 {@code PUT /api/auth/password}（验原密码）。
     *
     * @throws com.itwangkai.kb.common.exception.BizException 目标是自己（10001）、目标不存在（10004）
     */
    void resetPassword(Long id, ResetPasswordReq req);

    /**
     * 按 ID 取用户，不存在抛 10004。
     *
     * <p>暴露成接口方法是给<b>同模块</b>的 {@code AuthService} 用的；
     * 跨模块要用用户信息，应当走各自需要的 Service 接口，而不是注入本模块的 Mapper。
     */
    SysUser requireById(Long id);

    /**
     * 批量把用户 ID 解析成昵称。
     *
     * <p>给<b>其它模块</b>用的：知识库授权列表要把 {@code subjectId} 和 {@code grantedBy}
     * 补成名字，文档 §3.4.2 明确要求"已 join 填充，省一次请求"。
     * 跨模块只能走 Service 接口（文档 §5.3 规则 R2），所以 kb 模块不能自己去查
     * {@code sys_user}。
     *
     * <p><b>返回的 Map 里查不到的 ID，语义是"这个用户不存在"</b> ——
     * 调用方据此判"授权主体不存在"（业务码 20004）。
     * 已逻辑删除的用户不会出现（{@code BaseMapper} 的查询会自动带 {@code deleted = 0}），
     * 所以在授权场景里"被删掉的用户"和"查无此人"是一回事，这是刻意的：
     * 给一个已经删掉的账号授了权，那个权谁也用不上。
     *
     * <p>只按传入的 ID 查，不做全表加载 —— 用户表将来会长大，
     * 而调用方每次只需要一小撮 ID（授权列表当前页的主体）。
     *
     * @param ids 要解析的用户 ID；为 {@code null} 或空集合时直接返回空 Map，不查库
     * @return 用户 ID → 昵称；查不到的 ID 不会出现在 Map 里
     */
    Map<Long, String> idToName(Collection<Long> ids);
}
