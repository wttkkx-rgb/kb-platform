package com.itwangkai.kb.modules.doc.dto;

import lombok.Data;

/**
 * 合并分片的请求（文档 §3.5.4）。
 *
 * <p><b>为什么要客户端把 {@code fileMd5} 再传一遍</b>（init 时已经传过）：
 * 两次的用途不同。init 那次是"记账"（服务端拿它去判断要不要秒传，虽然现在恒 false）；
 * 这一次是**校验**：服务端把分片拼起来自己算一遍 MD5，和客户端声称的值比对。
 * 对得上才说明"碎片拼出来的就是用户想传的那个文件"—— 少一片、多一片、某片被截断、
 * 或者传输途中损坏，都会在这里暴露。不比对的话，用户会得到一份**内容不对但状态 READY**
 * 的文档，而那是所有结果里最坏的一种。
 *
 * <p>允许为空：为空时就用会话里 init 那一次记下的值（正常情况下两者相同）。
 * 不强制必填的理由是"服务端已经有这个值"，而强制必填会让一次手写的调试请求因为
 * "少传一个字段"被拒 —— 那属于接口在为难调用方，不是在做校验。
 *
 * <p><b>这里用 POJO 而不是 record</b>：两个字段都可缺省（{@code fileMd5} 缺失走 init 登记值、
 * {@code allowDuplicate} 缺失就是 false）。record 的 canonical 构造器每个参数都是
 * Jackson 的 creator 属性 —— 旧客户端只传 {@code fileMd5} 时，新加的字段会让反序列化
 * 直接失败（实测 HttpMessageNotReadableException → 400），契约向后兼容就破了。
 * POJO 缺字段留默认值，新老客户端都能用。
 */
@Data
public class DocUploadCompleteForm {

    /** 整文件 MD5（可选；为空则用 init 时记下的值） */
    private String fileMd5;

    /**
     * 确认重复上传（与直传的同名参数同语义，2026-10-24 加）：默认 {@code false}，
     * 同库已有「**整文件 MD5 相同**（内容一致，不看文件名）」的文档时先按
     * {@code 30006} 提醒；用户确认后带 {@code true} 重新合并即放行。
     */
    private boolean allowDuplicate;
}