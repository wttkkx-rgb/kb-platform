package com.itwangkai.kb.modules.aiconfig.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.aiconfig.entity.UserAiConfig;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code user_ai_config} 的 Mapper。
 *
 * <p><b>这里刻意只有 {@code BaseMapper}，没有 XML</b>，和 {@code modules/kb}、{@code modules/doc}、
 * {@code modules/chat} 那三个模块不一样（它们的列表查询都用显式 {@code LIMIT/OFFSET} +
 * 手写 {@code count*}）。差别在于本模块<b>没有列表</b>：只有"按 user_id 取一行"
 * 和"按 id 更新一行"两种操作，用 {@code LambdaQueryWrapper} 表达比写 XML 更不容易出错，
 * 而且不会有人拿它去翻页。
 *
 * <p>哪天这里冒出"列出所有用户的 AI 配置"（比如管理员看谁配了谁没配），
 * 那时应当按项目约定补一个手写 XML + 显式分页，而不是在这里 {@code selectList} 全表捞。
 */
@Mapper
public interface UserAiConfigMapper extends BaseMapper<UserAiConfig> {
}
