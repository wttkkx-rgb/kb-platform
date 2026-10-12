package com.itwangkai.kb.modules.kb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.kb.entity.KbGrant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 知识库授权表 Mapper（{@code kb_grant}，文档 §3.4）。
 *
 * <p>这一版只放了删库时需要的一条：{@code force} 删库要把该库的授权记录一并作废，
 * 否则授权行会指向一个不存在的库一直留着。授权本身的增删查在 §3.4 那一步补齐。
 */
@Mapper
public interface KbGrantMapper extends BaseMapper<KbGrant> {

    /**
     * 逻辑作废某个库的全部授权记录（删库时用，文档 §3.3.5 的级联删除）。
     *
     * <p>用 {@code UPDATE ... SET deleted = 1} 而不是物理删除：
     * 授权变更是要能追溯的（"谁在什么时候把某部门加进来的"），
     * 而且这张表行数不大。手写 SQL 不会自动带逻辑删除条件，
     * 所以这里显式写 {@code deleted = 0} 作为更新条件 —— 已经作废的行不要重复更新。
     */
    int logicDeleteByKbId(@Param("kbId") Long kbId);
}
