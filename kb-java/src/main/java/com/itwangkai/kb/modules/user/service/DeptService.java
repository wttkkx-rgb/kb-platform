package com.itwangkai.kb.modules.user.service;

import com.itwangkai.kb.modules.user.dto.DeptCreateReq;
import com.itwangkai.kb.modules.user.dto.DeptVO;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 部门服务。文档 §3.2.1 / §3.2.2。
 *
 * <p>除了对外接口用的 {@link #tree()}，还对外提供几个"结构查询"能力
 * （{@link #idToName()}、{@link #ancestorIdsOf}、{@link #selfAndDescendantIds}）。
 * 它们不是给 Controller 用的，而是给<b>其它模块通过 Service 接口调用</b>的 ——
 * 文档 §5.3 规则 R2 要求跨模块只能走 Service 接口、不许直接注入别人的 Mapper。
 * 用户列表要按"部门含子部门"过滤，权限判定要算祖先部门，都得靠这几个方法。
 */
public interface DeptService {

    /** 部门树，全量返回（文档 §3.2.1：数据量小，不分页） */
    List<DeptVO> tree();

    /** 新建部门，返回新部门 ID */
    Long create(DeptCreateReq req);

    /** 部门 ID → 名称。用于把 {@code deptId} 补成 {@code deptName}，避免前端再查一次 */
    Map<Long, String> idToName();

    /**
     * 某个部门的<b>严格祖先</b>部门 ID（不含自身，从近到远）。
     *
     * <p>权限判定要用：一条挂在祖先部门上的授权，只有在 {@code include_sub_dept = 1} 时
     * 才覆盖到下级部门的用户。
     */
    List<Long> ancestorIdsOf(Long deptId);

    /** 自身 + 全部后代部门 ID。用户列表的 {@code deptId} 过滤是"含子部门"的 */
    Set<Long> selfAndDescendantIds(Long deptId);
}
