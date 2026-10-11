package com.itwangkai.kb.modules.user.service;

import com.itwangkai.kb.modules.user.dto.ChangePasswordReq;
import com.itwangkai.kb.modules.user.dto.LoginReq;
import com.itwangkai.kb.modules.user.dto.LoginVO;
import com.itwangkai.kb.modules.user.dto.MeVO;

/**
 * 认证服务。文档 §3.1。
 */
public interface AuthService {

    /**
     * 登录：限流检查 → 校验账号密码 → 签发 JWT（文档 §3.1.1）。
     *
     * @param clientIp 客户端 IP，用于登录限流的 IP 维度。由 Controller 用
     *                 {@code ClientIp.resolve(request)} 解析后传入 ——
     *                 取 IP 是 HTTP 层的事，Service 不该自己去碰 Servlet API
     */
    LoginVO login(LoginReq req, String clientIp);

    /**
     * 退出登录：把当前 token 拉黑（文档 §3.1.2）。
     *
     * @param bearerToken 去掉 {@code "Bearer "} 前缀后的 token 原文；为 null 时静默返回
     */
    void logout(String bearerToken);

    /** 当前用户信息 + 可访问知识库（文档 §3.1.3），供前端首屏一次性聚合 */
    MeVO me();

    /**
     * 自助改密：校验原密码 → 写入新密码 → 作废该用户全部 token。
     *
     * <p><b>接口文档里没有这个接口</b>（§3.1 只有登录/退出/当前用户），属新增设计。
     *
     * <p>成功后<b>连本次请求用的这个 token 也会失效</b>，调用方必须重新登录 ——
     * 这是刻意的：改密码的语义就是"之前泄漏出去的凭据一律作废"，
     * 区别对待"当前这个"只会留下一个说不清来源的例外。
     */
    void changePassword(ChangePasswordReq req);
}
