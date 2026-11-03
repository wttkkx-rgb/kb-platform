package com.itwangkai.kb.modules.aiconfig.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.aiconfig.entity.PlatformAiConfig;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PlatformAiConfigMapper extends BaseMapper<PlatformAiConfig> {
    /** V8 预建单例，读后修改必须在同一事务内锁住该行，防止空 Key 保存覆盖另一管理员的新 Key。 */
    @Select("SELECT * FROM platform_ai_config WHERE id = 1 FOR UPDATE")
    PlatformAiConfig lockSingleton();
}
