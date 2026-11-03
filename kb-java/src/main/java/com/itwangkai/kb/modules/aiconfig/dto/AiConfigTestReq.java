package com.itwangkai.kb.modules.aiconfig.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.ToString;

/** 平台连接探测：地址可沿用已保存值；空 Key 仅在地址相同时复用平台密钥，支持免密模型。
 * 探测只请求模型列表，不调用聊天推理，也不保存请求中的临时配置。
 */
@Data
public class AiConfigTestReq {

    /** 覆盖用的 API 根地址；空则用库里已保存的 */
    @Size(max = 255, message = "baseUrl 过长")
    @Pattern(regexp = "^$|^https?://.+$", message = "baseUrl 必须以 http:// 或 https:// 开头")
    private String baseUrl;

    /** 覆盖用的 API Key；空且地址相同才用已保存值，否则免密。**不要打日志** */
    @Size(max = 512, message = "apiKey 过长")
    @ToString.Exclude
    private String apiKey;
}
