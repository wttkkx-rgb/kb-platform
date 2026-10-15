package com.itwangkai.kb.modules.chat.dto;

import java.util.List;

/**
 * <b>回显实际生效的权限过滤条件</b>（文档 §3.6.6 的 {@code data.filterSummary}）。
 *
 * <p>这个对象的存在意义只有一个：让"权限到底有没有生效"这件事<b>可以被看见</b>。
 * §3.6.6 的对抗测试用法就是「用无权限账号调同一问题，{@code segments} 必须为空」——
 * 而"为空"这个结果有太多种解释（真的没召回到？过滤把它拦掉了？Python 挂了？）。
 * 把实际下发的两个集合影出来，才能一眼分辨。
 *
 * <p>回显的是<b>求交集之后</b>的值，也就是真正传给 Python 的那一份，不是调用方传来的原始值。
 * 回显原始值会让这个字段完全失去意义 —— 那正是"看起来对"和"实际生效"的区别。
 *
 * @param deptIds 实际下发的部门集合（自身 + 祖先，见 {@code KbPermissionService#accessibleDeptIds}）
 * @param kbIds   实际下发的知识库集合（已与可见集合求交集）
 */
public record FilterSummaryVO(List<String> deptIds, List<String> kbIds) {
}
