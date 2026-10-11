package com.itwangkai.kb.modules.user.controller;

import com.itwangkai.kb.common.result.IdVO;
import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.user.convert.UserConverter;
import com.itwangkai.kb.modules.user.dto.ResetPasswordReq;
import com.itwangkai.kb.modules.user.dto.UserCreateReq;
import com.itwangkai.kb.modules.user.dto.UserQuery;
import com.itwangkai.kb.modules.user.dto.UserUpdateReq;
import com.itwangkai.kb.modules.user.dto.UserVO;
import com.itwangkai.kb.modules.user.service.UserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户接口（文档 §3.2.3 ~ §3.2.6）。
 *
 * <p>整个模块都要求 {@code KB_ADMIN}（文档在每个接口下都标了"需 KB_ADMIN"），
 * 所以注解打在<b>类</b>上，避免以后新增方法时漏写一个 —— 漏写的后果是普通用户
 * 也能改用户、改部门，属于越权，而且不会有任何报错提示。
 */
@RestController
@RequestMapping("/api/users")
@RequiredArgsConstructor
@PreAuthorize("hasRole('KB_ADMIN')")
public class UserController {

    private final UserService userService;

    /** 用户分页列表。{@code deptId} 过滤含子部门 */
    @GetMapping
    public Result<PageResult<UserVO>> page(@Valid UserQuery query) {
        return Result.ok(userService.page(query));
    }

    @PostMapping
    public Result<IdVO> create(@Valid @RequestBody UserCreateReq req) {
        return Result.ok(new IdVO(UserConverter.str(userService.create(req))));
    }

    /** 编辑用户。字段全部可选，只更新传入的（文档 §3.2.5） */
    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable String id, @Valid @RequestBody UserUpdateReq req) {
        userService.update(IdUtils.parseLong(id, "用户 ID"), req);
        return Result.ok();
    }

    /**
     * 管理员重置他人密码（新增接口，文档 §3.2 里没有）。
     *
     * <p>不需要原密码，所以<b>不能用来改自己</b>（Service 里会拒），
     * 这条规则是防"偷到管理员 token 就把管理员密码改掉"的账号夺权。
     */
    @PutMapping("/{id}/password")
    public Result<Void> resetPassword(@PathVariable String id, @Valid @RequestBody ResetPasswordReq req) {
        userService.resetPassword(IdUtils.parseLong(id, "用户 ID"), req);
        return Result.ok();
    }

    /**
     * 禁用用户（软删/停用，不物理删除，文档 §3.2.6）。
     *
     * <p>用 DELETE 而不是 PATCH 是照文档的路径约定；语义上是"停用"，
     * 数据仍在库里（{@code status = 0}），历史会话与审计不会断链。
     */
    @DeleteMapping("/{id}")
    public Result<Void> disable(@PathVariable String id) {
        userService.disable(IdUtils.parseLong(id, "用户 ID"));
        return Result.ok();
    }
}
