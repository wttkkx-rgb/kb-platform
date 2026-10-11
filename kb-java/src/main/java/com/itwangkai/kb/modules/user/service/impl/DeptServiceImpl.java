package com.itwangkai.kb.modules.user.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.IdUtils;
import com.itwangkai.kb.modules.user.convert.UserConverter;
import com.itwangkai.kb.modules.user.dto.DeptCreateReq;
import com.itwangkai.kb.modules.user.dto.DeptVO;
import com.itwangkai.kb.modules.user.entity.SysDept;
import com.itwangkai.kb.modules.user.mapper.SysDeptMapper;
import com.itwangkai.kb.modules.user.mapper.SysUserMapper;
import com.itwangkai.kb.modules.user.service.DeptService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 部门服务实现。
 *
 * <p>整体策略：<b>全量加载 + 内存建树</b>。部门数量在公司内部通常只有几十到上百，
 * 一次 {@code SELECT} 全取回来（走索引、无 JOIN）比递归 CTE 或多次往返简单得多，
 * 也不会有 N+1。文档 §3.2.1 也是这个口径。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeptServiceImpl implements DeptService {

    private final SysDeptMapper deptMapper;
    private final SysUserMapper userMapper;

    /** 全量部门，按 {@code sort} 升序、同序按 ID 升序 —— 保证树里同级顺序稳定 */
    private List<SysDept> listAll() {
        return deptMapper.selectList(new LambdaQueryWrapper<SysDept>()
                .orderByAsc(SysDept::getSort)
                .orderByAsc(SysDept::getId));
    }

    @Override
    public List<DeptVO> tree() {
        List<SysDept> all = listAll();
        Map<Long, Integer> userCounts = userCountByDept();

        Map<Long, DeptVO> voMap = new LinkedHashMap<>();
        for (SysDept dept : all) {
            DeptVO vo = new DeptVO();
            vo.setId(UserConverter.str(dept.getId()));
            vo.setParentId(UserConverter.str(dept.getParentId()));
            vo.setName(dept.getName());
            vo.setUserCount(userCounts.getOrDefault(dept.getId(), 0));
            voMap.put(dept.getId(), vo);
        }

        List<DeptVO> roots = new ArrayList<>();
        for (SysDept dept : all) {
            DeptVO vo = voMap.get(dept.getId());
            Long parentId = dept.getParentId();
            DeptVO parent = (parentId == null || parentId == SysDept.ROOT_PARENT_ID)
                    ? null : voMap.get(parentId);
            if (parent == null) {
                // 根节点；也包含"父部门已被删除"的孤儿节点 —— 挂在根上展示，
                // 而不是悄悄丢掉。丢了的话数据看起来是少了，但没人知道为什么。
                roots.add(vo);
            } else {
                parent.getChildren().add(vo);
            }
        }
        return roots;
    }

    @Override
    @Transactional
    public Long create(DeptCreateReq req) {
        Long parentId = IdUtils.parseLong(req.getParentId(), "上级部门");
        if (parentId != SysDept.ROOT_PARENT_ID && deptMapper.selectById(parentId) == null) {
            // 文档 §3.2.2 没规定失败码。这里用 10001 而不是 10004：
            // 是"提交的参数指向了一个不存在的东西"，属于入参问题，不是"你要的资源不存在"。
            throw new BizException(ResultCode.PARAM_INVALID, "上级部门不存在: " + parentId);
        }

        SysDept dept = new SysDept();
        dept.setParentId(parentId);
        dept.setName(req.getName().trim());
        dept.setSort(req.getSort() == null ? 0 : req.getSort());
        deptMapper.insert(dept);

        log.info("新建部门 id={} name={} parentId={}", dept.getId(), dept.getName(), parentId);
        return dept.getId();
    }

    @Override
    public Map<Long, String> idToName() {
        Map<Long, String> map = new HashMap<>();
        for (SysDept dept : listAll()) {
            map.put(dept.getId(), dept.getName());
        }
        return map;
    }

    @Override
    public List<Long> ancestorIdsOf(Long deptId) {
        if (deptId == null) {
            return List.of();
        }
        Map<Long, SysDept> byId = indexById();
        List<Long> ancestors = new ArrayList<>();
        Set<Long> visited = new HashSet<>();
        visited.add(deptId);

        SysDept current = byId.get(deptId);
        while (current != null && current.getParentId() != null
                && current.getParentId() != SysDept.ROOT_PARENT_ID) {
            Long parentId = current.getParentId();
            // 数据被改成环（A→B→A）时这里会无限循环。加 visited 兜底：
            // 宁可少算一层祖先，也不能把线程挂死 —— 那会让整个接口不可用。
            if (!visited.add(parentId)) {
                log.warn("部门层级存在环，已中断向上遍历：deptId={} parentId={}", deptId, parentId);
                break;
            }
            ancestors.add(parentId);
            current = byId.get(parentId);
        }
        return ancestors;
    }

    @Override
    public Set<Long> selfAndDescendantIds(Long deptId) {
        if (deptId == null) {
            return Set.of();
        }
        Map<Long, List<Long>> childrenOf = new HashMap<>();
        for (SysDept dept : listAll()) {
            childrenOf.computeIfAbsent(dept.getParentId(), k -> new ArrayList<>()).add(dept.getId());
        }

        Set<Long> result = new HashSet<>();
        Deque<Long> queue = new ArrayDeque<>();
        queue.add(deptId);
        result.add(deptId);
        while (!queue.isEmpty()) {
            Long current = queue.poll();
            for (Long child : childrenOf.getOrDefault(current, List.of())) {
                // 同样防环：重复访问就不再加，避免死循环
                if (result.add(child)) {
                    queue.add(child);
                }
            }
        }
        return result;
    }

    private Map<Long, SysDept> indexById() {
        Map<Long, SysDept> byId = new HashMap<>();
        for (SysDept dept : listAll()) {
            byId.put(dept.getId(), dept);
        }
        return byId;
    }

    private Map<Long, Integer> userCountByDept() {
        Map<Long, Integer> counts = new HashMap<>();
        for (Map<String, Object> row : userMapper.countGroupByDept()) {
            Object deptId = row.get("deptId");
            Object cnt = row.get("cnt");
            if (deptId instanceof Number d && cnt instanceof Number c) {
                counts.put(d.longValue(), c.intValue());
            }
        }
        return counts;
    }

}
