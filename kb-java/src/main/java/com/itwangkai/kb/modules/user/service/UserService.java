package com.itwangkai.kb.modules.user.service;

import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.modules.user.dto.ResetPasswordReq;
import com.itwangkai.kb.modules.user.dto.UserCreateReq;
import com.itwangkai.kb.modules.user.dto.UserQuery;
import com.itwangkai.kb.modules.user.dto.UserUpdateReq;
import com.itwangkai.kb.modules.user.dto.UserVO;
import com.itwangkai.kb.modules.user.entity.SysUser;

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
}
