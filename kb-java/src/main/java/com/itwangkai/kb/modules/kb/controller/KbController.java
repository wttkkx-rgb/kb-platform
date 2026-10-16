package com.itwangkai.kb.modules.kb.controller;

import com.itwangkai.kb.common.result.IdVO;
import com.itwangkai.kb.common.result.PageResult;
import com.itwangkai.kb.common.result.Result;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.kb.convert.KbConverter;
import com.itwangkai.kb.modules.kb.dto.KbCreateReq;
import com.itwangkai.kb.modules.kb.dto.KbDetailVO;
import com.itwangkai.kb.modules.kb.dto.KbQuery;
import com.itwangkai.kb.modules.kb.dto.KbStatsQuery;
import com.itwangkai.kb.modules.kb.dto.KbStatsVO;
import com.itwangkai.kb.modules.kb.dto.KbUpdateReq;
import com.itwangkai.kb.modules.kb.dto.KbUpdateVO;
import com.itwangkai.kb.modules.kb.dto.KbVO;
import com.itwangkai.kb.modules.kb.service.KbService;
import com.itwangkai.kb.modules.kb.service.KbStatsService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 知识库接口（文档 §3.3.1 ~ §3.3.5）。
 *
 * <p><b>类上没有 {@code @PreAuthorize}</b>，这点和 {@code UserController} 相反，
 * 是有意的：这几个接口只要求"已登录"（{@code SecurityConfig} 里
 * {@code /api/**} 已经是 {@code authenticated()}），再往下是<b>按库</b>判权限，
 * 不是按角色。是否允许看/改这个具体的库由 {@code KbPermissionService} 决定，
 * 也写成注解的话就会出现两套权限来源，而它们迟早会不一致。
 *
 * <p><b>§3.3.6 的统计看板</b>在 {@code GET /api/kb/stats}。它的路径与下面的
 * {@code GET /api/kb/{id}}（详情）看起来会冲突，实际不会：Spring 6 用的
 * {@code PathPattern} 在匹配时<b>字面量优先于路径变量</b>，所以 {@code /stats}
 * 稳定命中本类里那个更具体的方法。这一条不是"应该没事"，而是有断言钉着的
 * （{@code KbStatsApiWebTest}）—— 万一哪天路由规则变了，
 * {@code /stats} 会被当成 {@code id=stats} 走到详情接口、
 * 由 {@code IdUtils.parseLong} 抛 {@code 10001}，报错信息和真因隔得很远。
 */
@RestController
@RequestMapping("/api/kb")
@RequiredArgsConstructor
public class KbController {

    private final KbService kbService;

    private final KbStatsService kbStatsService;

    /** 新建知识库（§3.3.1）。任何登录用户都可以建，建出来归自己 */
    @PostMapping
    public Result<IdVO> create(@Valid @RequestBody KbCreateReq req) {
        return Result.ok(new IdVO(KbConverter.str(kbService.create(req))));
    }

    /** 知识库列表（§3.3.2）。只返回当前用户有权访问的库 */
    @GetMapping
    public Result<PageResult<KbVO>> page(@Valid KbQuery query) {
        return Result.ok(kbService.page(query));
    }

    /** 知识库详情（§3.3.3）。需该库 READ 权限 */
    @GetMapping("/{id}")
    public Result<KbDetailVO> detail(@PathVariable String id) {
        return Result.ok(kbService.detail(IdUtils.parseLong(id, "知识库 ID")));
    }

    /**
     * 统计看板（§3.3.6）。需登录；不传 {@code kbId} 时统计全部可见库。
     *
     * <p><b>参数对象上没有 {@code @Valid}</b>：三个参数全是 {@code String}，
     * 校验与解析都在 {@link KbStatsService} 里手写（理由见 {@code KbStatsQuery} 的类注释）。
     * 挂一个没有约束注解的 {@code @Valid} 只会让人以为这里做过校验。
     */
    @GetMapping("/stats")
    public Result<KbStatsVO> stats(KbStatsQuery query) {
        return Result.ok(kbStatsService.stats(query));
    }

    /**
     * 编辑知识库（§3.3.4）。需该库 MANAGE 权限。
     *
     * <p>返回值里的 {@code needReindex} 见 {@link KbUpdateVO}：切片参数真的改动了、
     * 且库内还有文档时为 {@code true}。前端拿到 true 应当提示"已有文档需要重建索引"。
     */
    @PutMapping("/{id}")
    public Result<KbUpdateVO> update(@PathVariable String id, @Valid @RequestBody KbUpdateReq req) {
        return Result.ok(kbService.update(IdUtils.parseLong(id, "知识库 ID"), req));
    }

    /**
     * 删除知识库（§3.3.5）。需该库 MANAGE 权限。
     *
     * <p>{@code force} 默认 false：库内还有文档就返回 {@code 20002}，不删。
     * 传 true 走级联。文档要求前端对这个操作做二次确认 ——
     * <b>提醒：级联目前只覆盖数据库</b>，对象存储文件与向量还没接，
     * 见 {@code KbServiceImpl#delete} 里那条 WARN。
     */
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id,
                              @RequestParam(name = "force", defaultValue = "false") boolean force) {
        kbService.delete(IdUtils.parseLong(id, "知识库 ID"), force);
        return Result.ok();
    }
}
