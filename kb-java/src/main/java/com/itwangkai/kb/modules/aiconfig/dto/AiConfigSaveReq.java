package com.itwangkai.kb.modules.aiconfig.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.ToString;

/** Key 留空时仅在地址不变时保留旧值；更换地址则清掉旧 Key。 */
@Data
public class AiConfigSaveReq {
    @NotBlank(message = "provider 不能为空")
    @Pattern(regexp = "^[a-z0-9_-]{1,32}$", message = "provider 只能是小写字母、数字、下划线或短横线，长度 1~32")
    private String provider;
    @NotBlank(message = "baseUrl 不能为空")
    @Size(max = 255, message = "baseUrl 过长")
    @Pattern(regexp = "^https?://.+$", message = "baseUrl 必须以 http:// 或 https:// 开头")
    private String baseUrl;
    @NotBlank(message = "chatModel 不能为空")
    @Size(max = 128, message = "chatModel 过长")
    private String chatModel;
    /** 可选：支持本地免密模型；显式清空已有 Key 走 DELETE /api-key。 */
    @Size(max = 512, message = "apiKey 过长")
    @ToString.Exclude
    private String apiKey;
}
