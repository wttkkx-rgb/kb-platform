package com.itwangkai.kb.modules.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itwangkai.kb.modules.chat.dto.ChatSessionRow;
import com.itwangkai.kb.modules.chat.entity.ChatSession;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 会话 Mapper（{@code chat_session}）。
 *
 * <p>会话的<b>创建 / 按 ID 查 / 逻辑删</b>都用 MyBatis-Plus 自带的
 * （它们会自动带 {@code deleted = 0}）；只有列表要 join 现算 {@code messageCount}，
 * 写在 {@code resources/mapper/ChatSessionMapper.xml} 里。
 *
 * <p><b>会话归属校验靠 {@code selectById} + 比 {@code userId}，不用"带用户条件的查询"</b>。
 * 两种写法安全性一样（都是"查出来再判"），但报错不同：带条件查会把"不是我的会话"
 * 和"会话不存在"压成同一个 null，于是只能回一个模糊的 404；
 * 分开判才能给出 §3.6.3 要求的 {@code 10003}（存在但不是你的）。
 * 这个区别在调试期很有用：前端能立刻分清"我 token 串了"和"ID 传错了"。
 */
@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSession> {

    /**
     * 统计某个用户的会话数。与 {@link #selectPage} 用同一套 where
     * （{@code user_id = ? AND deleted = 0}），保证"翻出来的条数"与"总数"对得上。
     *
     * @param userId 归属用户，<b>不接受 null</b>（调用方已登录）
     */
    long countByUser(@Param("userId") Long userId);

    /**
     * 分页查询某个用户的会话。
     *
     * <p><b>用显式 {@code LIMIT/OFFSET}，不让分页拦截器改写</b>：这条查询里带标量子查询，
     * 拦截器的 count 优化依赖 JSqlParser 把 select 列表替换成 {@code COUNT(*)}，
     * 改写结果不一定还是想要的那条。与其赌它，不如两条 SQL 都自己写清楚
     * （count 见 {@link #countByUser}）。与 {@code KbInfoMapper} / {@code KbDocMapper} 同一条规矩。
     *
     * <p><b>排序是 {@code COALESCE(last_message_at, created_at)} 而不是 {@code last_message_at}</b>：
     * 刚建、还没提问的会话那一列是 {@code NULL}，而 MySQL 的 {@code ORDER BY ... DESC}
     * 把 NULL 排在最<b>后</b> —— 用户建完会话跳到列表，会发现它躺在最底下，
     * 看着像"没建成功"。取 {@code COALESCE} 之后新会话按创建时间参与排序，自然靠前。
     *
     * <p><b>末尾的 {@code id DESC} 不能去掉</b>：同一毫秒建的两个会话（或时间被批量刷平的数据）
     * 没有兜底列时，MySQL 不保证顺序稳定，翻页会看到重复行、漏行。
     * 这条在 {@code KbDocMapper.xml} 里已经踩过一次，真库上也验过。
     *
     * @param userId 归属用户
     * @param limit  每页条数
     * @param offset 偏移量 = (pageNum - 1) * pageSize
     */
    List<ChatSessionRow> selectPage(@Param("userId") Long userId,
                                    @Param("limit") int limit,
                                    @Param("offset") int offset);

    /**
     * 把 {@code last_message_at} 推到数据库当前时间。§3.6.5 的问答在每一轮结束时调它，
     * 否则会话列表（按 {@code COALESCE(last_message_at, created_at)} 倒序）永远不动，
     * 用户刚问完的会话会沉在下面。
     *
     * <p><b>为什么手写 UPDATE 而不是 {@code updateById}</b>：{@code updateById} 会把实体里
     * 所有非 null 字段写进 SET，而实体是从库里查出来的 → {@code updated_at} 被显式写回旧值，
     * 数据库的 {@code ON UPDATE CURRENT_TIMESTAMP(3)} <b>永不触发</b>
     * （见 {@code ChatSession#updatedAt} 的注释与那条 {@code UpdatedAtNotWrittenOnUpdateTest}）。
     *
     * <p><b>为什么用 {@code CURRENT_TIMESTAMP(3)} 而不是从 Java 传时间进来</b>：与
     * {@code ChatSessionServiceImpl} 里"createdAt 从库里读回来"同一条理由 ——
     * 少一个时间源。Java 的时钟与 MySQL 的时钟差几毫秒时，{@code last_message_at}
     * 会小于同一行消息的 {@code created_at}，那对数据读起来像 bug。
     *
     * <p>带 {@code deleted = 0}：手写 SQL 不会自动带逻辑删除条件（见本文件与 XML 的注释）。
     *
     * @param sessionId 会话 ID。<b>调用方必须先验归属</b>
     * @return 受影响行数（0 表示会话不存在或已删 —— 调用方只记日志，不报错）
     */
    int touchLastMessageAt(@Param("sessionId") Long sessionId);
}
