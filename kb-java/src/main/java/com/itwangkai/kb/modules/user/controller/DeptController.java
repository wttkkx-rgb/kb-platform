package com.itwangkai.kb.modules.user.controller;

import com.itwangkai.kb.common.result.IdVO;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.modules.user.convert.UserConverter;
import com.itwangkai.kb.modules.user.dto.DeptCreateReq;
import com.itwangkai.kb.modules.user.dto.DeptVO;
import com.itwangkai.kb.modules.user.service.DeptService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 部门接口（文档 §3.2.1、§3.2.2）。
 *
 * <p>读接口（树）只要登录即可 —— 授权配置页的部门选择器需要它，普通用户也会看到自己的部门。
 * 写接口按文档要求 {@code KB_ADMIN}。
 */
@RestController
@RequestMapping("/api/depts")
@RequiredArgsConstructor
public class DeptController {

    private final DeptService deptService;

    /** 部门树。供授权页的部门选择器使用，全量返回不分页 */
    @GetMapping("/tree")
    public Result<List<DeptVO>> tree() {
        return Result.ok(deptService.tree());
    }

    /** 新建部门。文档 §3.2.2 标注"需 KB_ADMIN" */
    @PostMapping
    @PreAuthorize("hasRole('KB_ADMIN')")
    public Result<IdVO> create(@Valid @RequestBody DeptCreateReq req) {
        return Result.ok(new IdVO(UserConverter.str(deptService.create(req))));
    }
}
