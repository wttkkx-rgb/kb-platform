package com.itwangkai.kb.modules.internal.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * AI 检索日志表 {@code ai_retrieval_log}（V1 第 9 张表，写入方只有 {@code #37} 回调）。
 *
 * <p>它的用途写在建表注释里：为「每周看一次 bad case」的迭代闭环提供数据源。
 * 所以设计的重心全在<b>能不能事后复盘</b>上，而不是查询性能。
 *
 * <p><b>三处类型与文档不一致，都是刻意的、都写在这儿：</b>
 * <ul>
 *   <li>{@code sessionId} / {@code messageId} —— {@code §3.7.2} 的字段表标的是
 *       <b>string</b>，而列是 {@code BIGINT}（指向 {@code chat_session.id} /
 *       {@code chat_message.id}）。服务层做<b>宽容转换</b>：能解析就存数字，
 *       解析不了存 {@code NULL} 并记 WARN，不能让一条日志因为一个辅助字段整条丢掉。</li>
 *   <li>{@code segmentIds} —— 回调给的是 {@code string[]}，列是 {@code JSON}。
 *       实体里就用 {@code String} 装序列化结果：MyBatis 把字符串绑到 JSON 列上，
 *       MySQL 会校验并转换，非法 JSON 直接报错（而不是存进去一串畸形文本）。
 *       <b>不要</b>改成 {@code List}：那要靠 TypeHandler 才知道怎么写出，
 *       而这张表眼下只有"写"没有"读"。</li>
 *   <li>{@code topScore} 用 {@code BigDecimal} 对齐 {@code DECIMAL(6,5)}。
 *       用 {@code Double} 会在绑定时多一次二进制浮点转换，分数这种要聚合的字段没必要冒这个险。</li>
 * </ul>
 *
 * <p><b>本表没有 {@code updated_at}</b>（日志只增不改），所以不存在
 * {@code updateStrategy = NEVER} 那套问题 —— 这也解释了为什么只有它是纯 append-only。
 */
@Data
@TableName("ai_retrieval_log")
public class AiRetrievalLog {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 链路 ID（{@code X-Trace-Id}），全链路贯通浏览器 → Java → Python */
    private String traceId;

    /** 会话定位 → {@code chat_session.id}；可为空（检索调试不走会话） */
    private Long sessionId;

    /** 消息定位 → {@code chat_message.id}；可为空 */
    private Long messageId;

    /** 用户问题。**入库前做归一化**（§3.7.2），归一化的口径见服务层 */
    private String question;

    /** 是否有召回：{@code true} 有 / {@code false} 无（命中率分子） */
    private Boolean hit;

    /** 是否拒答：{@code true} 是 / {@code false} 否（拒答率分子） */
    private Boolean rejected;

    /** 召回最高分（0~1 的相似度）；无召回时为 {@code null} */
    private BigDecimal topScore;

    /** 命中片段 ID 数组的 JSON 文本，用于 bad case 回溯 */
    private String segmentIds;

    /** 耗时（ms） */
    private Integer latencyMs;

    /** 创建时间。交给数据库默认值，实体里不赋值（insert 时非 null 才会进 SQL） */
    private LocalDateTime createdAt;
}
