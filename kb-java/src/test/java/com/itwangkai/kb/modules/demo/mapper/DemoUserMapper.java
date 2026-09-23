package com.itwangkai.kb.modules.demo.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.demo.entity.DemoUser;
import org.apache.ibatis.annotations.Mapper;

/**
 * 冒烟测试用的 Mapper。继承 MyBatis-Plus 的 {@link BaseMapper} 即可白拿
 * insert / selectById / selectList / deleteById 等单表 CRUD，无需写任何 XML。
 */
@Mapper
public interface DemoUserMapper extends BaseMapper<DemoUser> {
}
