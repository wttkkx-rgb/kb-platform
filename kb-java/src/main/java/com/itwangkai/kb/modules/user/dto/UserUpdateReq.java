package com.itwangkai.kb.modules.user.dto;

import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 编辑用户入参（文档 §3.2.5）。<b>字段全部可选，只更新传入的</b>。
 *
 * <p>文档特别提醒：<b>变更 {@code deptId} 会实时改变该用户的可检索范围</b>
 * （权限过滤用的是 {@code sys_user.dept_id}，不是登录时的快照）。
 * 所以改完部门后，这个用户手上<b>还没过期的 token 里的 deptId 就过期了</b> ——
 * 这是当前实现的一个已知缺口，见 {@code UserServiceImpl#update} 里的说明。
 */
@Data
public class UserUpdateReq {

    @Size(max = 32, message = "昵称不能超过 32 个字符")
    private String nickname;

    /** 传了就必须存在，否则 20004 */
    private String deptId;

    /** 传了就整体替换（不是追加）；传空数组表示"没有任何角色" */
    private List<String> roles;

    /** 1 启用 / 0 禁用。传 0 等价于禁用（同时逻辑删除 + 踢下线） */
    private Integer status;
}
