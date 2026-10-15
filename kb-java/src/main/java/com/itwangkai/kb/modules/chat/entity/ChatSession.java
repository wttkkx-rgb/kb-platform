package com.itwangkai.kb.modules.chat.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 问答会话表 {@code chat_session}（V1 第 7 张表，对应接口 {@code /api/chat/sessions*}）。
 *
 * <p>会话<b>不写向量库</b>（§3.6.4 明写「向量库不受影响」），删会话只动物化到这张表和
 * {@link ChatMessage}，检索侧一行都不用动。
 *
 * <p><b>列表的 {@code messageCount} 不在这里</b>：那一列在表里不存在，是
 * {@code ChatSessionMapper#selectPage} 现算的标量子查询。别为了省一次子查询加冗余列 ——
 * 它会立刻变成需要维护的一致性负担（每插一条消息都要 +1，删消息要 -1，软删要跳过）。
 */
@Data
@TableName("chat_session")
public class ChatSession {

    /** 标题默认值，与 DDL 的 {@code DEFAULT '新会话'} 一致（§3.6.1） */
    public static final String DEFAULT_TITLE = "新会话";

    /** 标题长度上限，与 DDL 的 {@code VARCHAR(128)} 一致 */
    public static final int TITLE_MAX_LENGTH = 128;

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 归属用户 → {@code sys_user.id}。列表只返回本人的会话 */
    private Long userId;

    private String title;

    /**
     * 限定检索的知识库 ID 数组，<b>存 JSON 数组文本</b>。
     *
     * <p>{@code NULL} = 不限（实际仍与用户可见集合求交集）；<b>不存 {@code []}</b> ——
     * 空数组与 NULL 在"有没有限定范围"这个问题上语义相同，留两种表示只会让
     * 读取方每次都要判两次（与 {@code ai_retrieval_log.segment_ids} 同一个取舍）。
     */
    private String kbIds;

    /**
     * 最后一条消息的时间，同时是列表排序字段。新建会话时为 {@code NULL}（还没有消息）。
     *
     * <p>列表排序用的是 {@code COALESCE(last_message_at, created_at)}，不是直接按它排 ——
     * 否则一个刚建、还没提问的会话会被 NULL 顶到列表最底部，用户会以为没建成功。
     */
    private LocalDateTime lastMessageAt;

    private LocalDateTime createdAt;

    /**
     * 最后更新时间。<b>不由应用写入</b>，交给数据库的 {@code ON UPDATE CURRENT_TIMESTAMP(3)}。
     *
     * <p>{@code updateStrategy = NEVER} 不能去掉，理由与 {@code SysUser#updatedAt} 相同：
     * {@code updateById(entity)} 会把实体里所有非 null 字段写进 SET，实体是从库里查出来的、
     * 这个字段一定非 null，于是被显式写回旧值、数据库的 ON UPDATE 永远不触发。
     *
     * <p>本表目前的写路径是 MyBatis-Plus 的逻辑删除（{@code UPDATE chat_session SET deleted = 1}）
     * 与手写 UPDATE，两者<b>都不把 {@code updated_at} 列进 SET</b>，所以它是真的会动的 ——
     * 这一点在真库上用 {@code tools/verify/chat_api.py} 验（H2 证不了）。留着这个注解防的是
     * 以后有人图省事改成 {@code updateById}。
     */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime updatedAt;

    private Integer deleted;
}
