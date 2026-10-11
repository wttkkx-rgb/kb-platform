package com.itwangkai.kb.modules.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.user.entity.SysDept;
import org.apache.ibatis.annotations.Mapper;

/**
 * 部门表访问。单表 CRUD 全部由 {@link BaseMapper} 提供。
 *
 * <p>部门树是"全量查出 + 内存里建树"（见 DeptServiceImpl），所以这里不需要递归 CTE 之类的写法。
 */
@Mapper
public interface SysDeptMapper extends BaseMapper<SysDept> {
}
