package com.itwangkai.kb.modules.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.user.entity.SysUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 用户表访问。单表 CRUD 全部由 {@link BaseMapper} 提供，不写 XML。
 *
 * <p>逻辑删除（{@code deleted}）由全局配置自动处理：{@code selectById} 之类的查询会自动带上
 * {@code deleted = 0}，{@code deleteById} 会自动变成 {@code UPDATE ... SET deleted = 1}。
 * <b>手写 SQL（含 XML）不会自动带上</b>，所以下面那条注解 SQL 里 {@code deleted = 0} 是手写的，
 * 不能删。
 */
@Mapper
public interface SysUserMapper extends BaseMapper<SysUser> {

    /**
     * 按部门统计<b>直属</b>人数，供部门树填充 {@code userCount}。
     *
     * <p>为什么不落计数列：部门表存 {@code user_count} 就得在新建/编辑/禁用用户、
     * 以及部门变动时同步维护，漏一处就永久漂移，而且漂移了没有任何报错。
     * 部门数量少、这个查询走 {@code sys_user.dept_id} 索引，现算更可靠。
     *
     * <p>返回 {@code List<Map>} 而不是自定义类型：只有两个字段，为此引入一个
     * record 或 DTO 类不划算。列名用别名固定成 {@code deptId}/{@code cnt}，
     * 不依赖 {@code mapUnderscoreToCamelCase} 对 Map 结果是否生效。
     */
    @Select("SELECT dept_id AS deptId, COUNT(*) AS cnt FROM sys_user WHERE deleted = 0 GROUP BY dept_id")
    List<Map<String, Object>> countGroupByDept();
}
