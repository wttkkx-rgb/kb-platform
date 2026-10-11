package com.itwangkai.kb.common.result;

/**
 * "新建成功，返回新 ID"的统一出参。
 *
 * <p>文档里这类响应的形状是一致的：§3.2.2 新建部门 → {@code {"id":"1003"}}、
 * §3.2.4 新建用户 → {@code {"id":"..."}}、§3.3.1 新建知识库 → {@code {"id":"..."}}。
 * 与其在三个模块里各写一个 {@code Map.of("id", ...)} 或各定义一个小 VO，
 * 不如共用一个 —— 前端也能用同一段取值代码。
 *
 * <p>ID 是 String，理由见 {@link com.itwangkai.kb.modules.user.dto.UserVO}（JS 精度丢失）。
 */
public record IdVO(String id) {
}
