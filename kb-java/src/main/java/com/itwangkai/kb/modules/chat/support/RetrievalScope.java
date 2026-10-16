package com.itwangkai.kb.modules.chat.support;

import java.util.List;

/**
 * 一次检索 / 问答要下发给 Python 的<b>可见范围</b>（文档 §4.2 的 {@code deptIds} 与 {@code kbIds}）。
 *
 * <p>把这两个集合包成一个值而不是各传各的，是为了让"它们是一组、必须一起判空"这件事
 * 在类型上就成立 —— 上一版是两个 {@code List<String>} 平铺在方法里，调用方很容易只判其中一个。
 *
 * @param deptIds 可见部门 = 当前用户的<b>自身部门 + 全部严格祖先</b>（待定项 ⑪ 的口径）
 * @param kbIds   可见知识库 = 调用方给的范围 与 用户可见集合的<b>交集</b>（保序）
 */
public record RetrievalScope(List<String> deptIds, List<String> kbIds) {

    /**
     * 可见范围为空 —— <b>调用方必须短路，不能把它下发给 Python</b>。
     *
     * <p>为什么不能传空集合下去（§4.2 的硬性要求）：空数组在对面有两种合理解读 ——
     * 「不过滤」（等于全库检索）或「没有可查的库」（返回空）。我们无法保证它选后者，
     * 而选错的那一次的后果是跨部门泄漏。所以判空必须发生在 Java 侧，
     * 这是**失败方向朝收紧**：宁可答不出来，不能答出不该看的。
     *
     * <p>{@code deptIds} 更不能为空：{@code AiRetrieveReq} / {@code AiChatReq} 的注释都写着它必须非空，
     * 而权限过滤在 Python 侧完全依赖它 —— 传空了等于把过滤条件撤掉。
     */
    public boolean isEmpty() {
        return deptIds.isEmpty() || kbIds.isEmpty();
    }
}
