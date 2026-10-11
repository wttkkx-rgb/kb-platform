package com.itwangkai.kb.modules.user.dto;

/**
 * 登录出参（文档 §3.1.1）。
 *
 * @param token      JWT 原文，前端存 sessionStorage（本项目按文档用 sessionStorage，
 *                   不用 localStorage —— 关掉标签页即失效，缩小 token 被窃取的时间窗）
 * @param expiresIn  有效期（秒），默认 7200
 * @param user       用户信息，结构见 {@link UserVO}
 */
public record LoginVO(String token, long expiresIn, UserVO user) {
}
