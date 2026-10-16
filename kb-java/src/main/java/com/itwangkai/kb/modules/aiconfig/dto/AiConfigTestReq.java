package com.itwangkai.kb.modules.aiconfig.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.ToString;

/**
 * 「测试连接」请求（{@code POST /api/user/ai-config/test}）。
 *
 * <p>两个字段都<b>可选</b>，这是刻意的，为的是支持"**先测再存**"这个操作顺序：
 * 用户刚粘贴进来一把 Key，还没保存，就想先确认它能不能用。若这个接口只能读库里的配置，
 * 用户就必须"先保存一把可能是错的 Key → 再测试 → 再改"，中间那一步会把错的 Key 落库。
 *
 * <p>取值规则（两个字段一致）：<b>有值就用请求里的，空/不传就回落到库里已保存的</b>。
 * 回落是必要的 —— 用户改完 provider、Key 早就存好了，只是想确认新地址通不通，
 * 这时前端不该（也无法）把明文再拼一遍。
 *
 * <p>与保存接口一样，<b>没有 {@code userId}</b>：回落只会在"当前登录人自己那一行"里找。
 *
 * <p>注意这里没有 {@code chatModel}：探测打的是 {@code /models}（列模型），
 * 跟"选哪个模型"无关。把模型也放进来会让人以为"测的是这个模型可用不可用"，
 * 那是另一件事（要真发一次推理请求，会产生计费）。
 */
@Data
public class AiConfigTestReq {

    /** 覆盖用的 API 根地址；空则用库里已保存的 */
    @Size(max = 255, message = "baseUrl 过长")
    @Pattern(regexp = "^$|^https?://.+$", message = "baseUrl 必须以 http:// 或 https:// 开头")
    private String baseUrl;

    /** 覆盖用的 API Key；空则用库里已保存的（解密后使用）。**不要打日志** */
    @Size(max = 512, message = "apiKey 过长")
    @ToString.Exclude
    private String apiKey;
}
