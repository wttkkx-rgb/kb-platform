package com.itwangkai.kb.common.result;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 全局错误码。
 *
 * <p>区间约定（与接口文档 1.4 一致）：
 * <ul>
 *   <li>0            成功</li>
 *   <li>1xxxx        通用：参数、认证、权限、资源</li>
 *   <li>2xxxx        知识库 / 授权域</li>
 *   <li>3xxxx        文档域</li>
 *   <li>4xxxx        AI 服务域</li>
 *   <li>5xxxx        基础设施域</li>
 *   <li>99999        未知系统异常</li>
 * </ul>
 *
 * <p>每个码同时携带一个 HTTP 状态码：协议层与安全层用真实 HTTP 状态（400/401/403/404/500），
 * 纯业务规则冲突仍返回 HTTP 200 + 业务码。这样前端只需一套判断逻辑。
 */
@Getter
@RequiredArgsConstructor
public enum ResultCode {

    SUCCESS(0, 200, "success"),

    // ---------- 1xxxx 通用 ----------
    PARAM_INVALID(10001, 400, "参数校验失败"),
    UNAUTHORIZED(10002, 401, "登录已过期，请重新登录"),
    FORBIDDEN(10003, 403, "无权访问该资源"),
    NOT_FOUND(10004, 404, "资源不存在"),
    RATE_LIMITED(10005, 200, "请求过于频繁，请稍后重试"),

    // ---------- 2xxxx 知识库 / 授权 ----------
    KB_NAME_DUPLICATE(20001, 200, "知识库名称已存在"),
    KB_HAS_DOCS(20002, 200, "知识库下仍有文档，禁止删除"),
    GRANT_DUPLICATE(20003, 200, "该主体已授权"),
    GRANT_SUBJECT_INVALID(20004, 200, "授权主体不存在"),

    // ---------- 3xxxx 文档 ----------
    DOC_TYPE_UNSUPPORTED(30001, 200, "仅支持 PDF / Word / Markdown"),
    DOC_TOO_LARGE(30002, 200, "文件超过大小限制"),
    DOC_STATUS_ILLEGAL(30003, 200, "当前状态不允许该操作"),
    DOC_PARSE_FAILED(30004, 200, "文档解析失败"),
    DOC_INDEX_NOT_READY(30005, 200, "文档尚未完成向量化"),
    /**
     * 同库已存在内容相同的文件（**按整文件 MD5 判"同一份"，不看文件名**），
     * **提醒级不是闸门**：前端收到后弹"仍要上传？"，用户确认后带
     * {@code allowDuplicate=true} 重新提交即可。与 {@code 20001}（库名重复是硬拒绝）
     * 刻意分开：文档重复传两份是合理需求（同一份制度贴两个标题），所以只提醒、不替用户决定。
     */
    DOC_DUPLICATE(30006, 200, "该知识库已存在内容相同的文件"),

    // ---------- 4xxxx AI 服务 ----------
    AI_TIMEOUT(40001, 200, "知识库服务响应超时，请稍后重试"),
    AI_UNAVAILABLE(40002, 200, "知识库服务暂不可用"),
    /** 注意：这不是故障，是 Agent 拒答的正常业务语义，前端应展示文案而非报错弹窗 */
    AI_NO_CONTEXT(40003, 200, "未找到相关依据"),
    /**
     * 用户自己那把 API Key 被上游拒了（401/403）。与 40002 刻意分开：
     * 40002 意味着"我们这边的 AI 服务/网络有问题，等等再试"，
     * 而这个码意味着"你的 Key 不对，去设置里改" —— 用户要采取的动作完全不同。
     * 混成一个码的话，用户会对着一个"凭据不对"狂点重试。
     */
    AI_CREDENTIAL_INVALID(40004, 200, "AI 凭据无效：上游拒绝了该 API Key"),
    /**
     * 探测凭据时上游没有模型列表接口（404/405）。**不等于凭据无效** ——
     * 有些自建/代理网关只实现了 {@code /chat/completions}。所以不能报 40004，
     * 否则用户会去换一把本来没问题的 Key。
     */
    AI_MODEL_LIST_UNSUPPORTED(40005, 200, "该地址没有模型列表接口，无法验证凭据（请检查 baseUrl 是否正确）"),
    /** 这个用户还没填过 Key。前端据此直接把焦点给到输入框，而不是弹一条"失败"。 */
    AI_NOT_CONFIGURED(40006, 200, "尚未配置 API Key，请先在「我的 AI 设置」里填写"),

    // ---------- 5xxxx 基础设施 ----------
    STORAGE_ERROR(50001, 200, "对象存储异常"),
    MQ_SEND_FAILED(50002, 200, "任务投递失败"),

    // ---------- 兜底 ----------
    SYSTEM_ERROR(99999, 500, "系统繁忙，请稍后重试");

    private final int code;
    private final int httpStatus;
    private final String message;
}
