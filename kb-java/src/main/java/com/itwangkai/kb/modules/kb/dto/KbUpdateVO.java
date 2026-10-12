package com.itwangkai.kb.modules.kb.dto;

/**
 * 编辑知识库的出参（文档 §3.3.4 要求的提示字段）。
 *
 * <p>文档原文是「接口在返回中给出提示字段 {@code needReindex: true}」。
 * 这里对它做了一点<b>收窄</b>，两件事都能让它为 true 才返回 true：
 * <ol>
 *   <li>本次确实改了切片相关参数（{@code chunkSize} / {@code chunkOverlap} / {@code embeddingModel}）
 *       —— 传了但值没变不算改；</li>
 *   <li>这个库下<b>还有文档</b>（{@code docCount > 0}）。</li>
 * </ol>
 *
 * <p>加第 2 条的理由：空库里没有任何切片，让它去重建索引是句空话。用户在一个刚建好的
 * 空库上改了 {@code chunkSize}，弹一句"需要重建索引，请对每个文档触发 reindex"，
 * 只会让人怀疑自己漏了一步 —— 而实际上什么都不会发生，新参数对新上传的文档
 * 本来就直接生效。所以"没有文档"时返回 {@code false} 是更准确的回答，
 * 不是偷懒。
 *
 * @param needReindex 是否需要提示用户去重建索引，判定规则见上
 */
public record KbUpdateVO(boolean needReindex) {
}
