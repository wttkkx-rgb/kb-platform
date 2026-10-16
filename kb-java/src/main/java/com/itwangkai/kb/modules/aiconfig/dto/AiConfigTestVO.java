package com.itwangkai.kb.modules.aiconfig.dto;

import java.util.List;

/**
 * 「测试连接」出参（{@code POST /api/user/ai-config/test}）。
 *
 * <p><b>没有 {@code ok} 字段</b>：这个对象只在成功时被构造出来 —— 凭据被拒、地址不通、
 * 超时都是抛业务码（40004 / 40002 / 40001 / 40005）。加一个恒为 {@code true} 的布尔
 * 只会让前端多写一个永假的分支，还会让人怀疑"是不是有 ok=false 的路径我没处理"。
 *
 * <p><b>{@code models} 是"方便选择模型"这件事的数据来源</b>：探测成功时顺带把上游
 * {@code /models} 返回的 id 列表带回来，前端直接填进下拉框，用户不用手打模型名。
 * 上游没给列表（或列表为空）时这里是空数组，配合 {@link #message} 说明情况 ——
 * 那不是失败，用户仍然可以手填。
 *
 * @param models    可用模型 id 列表，可能为空数组，不会是 {@code null}
 * @param latencyMs 这次探测实际用了多久（毫秒）。显示给用户，让他知道"慢"是网络还是配置问题
 * @param baseUrl   实际探测用的地址（规整过、去了尾斜杠）。回显它是为了在用户填了
 *                  "看起来对但少个 /v1"这种地址时，让他一眼看出后端用的是什么
 * @param message   人话结论，直接给用户看，如"连接成功，取到 12 个可用模型"
 */
public record AiConfigTestVO(
        List<String> models,
        long latencyMs,
        String baseUrl,
        String message) {
}
