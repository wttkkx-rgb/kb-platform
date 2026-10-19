package com.itwangkai.kb.ai.dto;

import lombok.Data;

import java.util.List;

/**
 * {@code POST /ai/purge} 的请求体（文档 §4.6）。
 *
 * <p>删文档 / 删库时，让 kb-ai 把它的切片一起清掉 —— 这是 §3.5.8、§3.3.5 里
 * 「投递删除任务」那一句缺失的另一半。
 *
 * <p><b>为什么 {@code kbId} 必填，即使只删一个文档</b>：
 * kb-ai 那侧的删除是"按库收窄 + 按文档收窄"的双条件。只按 {@code docId} 删的写法
 * 存在跨库误删的口子（同一个 docId 出现在两个库里时会一并清掉），
 * 而 docId 是雪花号、眼下全库唯一 —— 也就是说那个口子"目前撞不上"。
 * 把一条只靠"目前撞不上"成立的条件写进契约是不行的，所以这里强制带 {@code kbId}。
 */
@Data
public class AiPurgeReq {

    /** 知识库 ID（{@code kb_info.id} 的字符串形式）。<b>必填</b>。 */
    private String kbId;

    /**
     * 要清掉的文档 ID。
     *
     * <p><b>两种粒度靠这个字段区分</b>：
     * <ul>
     *   <li>非空 → 只清这些文档的切片（删文档）；</li>
     *   <li>{@code null}（不设这个字段）→ 清整个库（删库）。</li>
     * </ul>
     *
     * <p><b>绝不要传空集合</b>：空集合的语义在 kb-ai 侧被定成"一行都不删"（fail-safe），
     * 所以传 {@code List.of()} 什么也不会发生。而如果哪天有人把它"顺手"改写成
     * "空 = 未限定 = 整库"，删一个文档就会把整个库的切片清空。
     * 两个方向都不该靠"改的人记得"，所以 kb-ai 侧有
     * {@code test_purge_empty_doc_ids_deletes_nothing} 钉着，
     * 这边靠本注释 + 调用点只传 {@code List.of(docId)} 或 {@code null}。
     */
    private List<String> docIds;
}
