package com.itwangkai.kb.modules.aiconfig.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.ToString;

/**
 * 「我的 AI 设置」保存请求（{@code PUT /api/user/ai-config}）。
 *
 * <p><b>没有 {@code userId} 字段，这不是漏了</b>。归属永远取
 * {@code UserContext.currentUserId()}，客户端无法指定"改谁的配置"。
 * 少掉一个入参 = 少掉一整类越权可能（不需要写 {@code if (!id.equals(me)) throw ...}
 * 那种容易漏、也容易在重构中丢掉的判断）。同理，本接口**不分管理员与普通用户**：
 * 每个人只能写自己那一行，管理员也不能改别人的（他能改别人的密码，但不需要知道别人的 Key）。
 *
 * <p><b>{@code apiKey} 的三种取值语义</b>（这条约定前端必须知道）：
 * <ul>
 *   <li>{@code null} 或省略 —— <b>不改</b>。前端回填时拿不到明文，本来也不该回填，
 *       所以"空着不动"是常态。</li>
 *   <li>空串 / 全空白 —— 同样<b>不改</b>。刻意与"清空"分开：清空是破坏性操作，
 *       必须有专门的显式动作（{@code DELETE /api/user/ai-config/api-key}），
 *       否则前端某次误发一个空字符串就把用户的 Key 抹掉了，而用户看不到任何提示。</li>
 *   <li>有内容 —— 用新值覆盖，并刷新打码提示。</li>
 * </ul>
 * 换句话说：<b>本接口永远只增不减</b>，减少只有一个入口。
 *
 * <p>{@code @ToString.Exclude} 在 {@code apiKey} 上：本类是 {@code @Data}，
 * 默认 {@code toString()} 会把它打出来。这个字段是全工程最不该进日志的东西之一。
 */
@Data
public class AiConfigSaveReq {

    /**
     * 供应商标识。前端下拉里的预设（openai / dashscope / deepseek / moonshot / zhipu / custom）
     * 由前端维护 —— 后端**不按它分支**，只校验形状。
     *
     * <p>为什么不给它 {@code @Pattern} 白名单枚举：那样每加一个厂商都要改后端并发一次版，
     * 而它实际只影响回显与"下次打开页面时选中哪一项"。用 slug 形状校验足够拦掉脏数据。
     */
    @NotBlank(message = "provider 不能为空")
    @Pattern(regexp = "^[a-z0-9_-]{1,32}$",
            message = "provider 只能是小写字母、数字、下划线或短横线，长度 1~32")
    private String provider;

    /**
     * API 根地址，如 {@code https://api.deepseek.com/v1}。
     *
     * <p>只放行 {@code http://} 与 {@code https://} 两种 scheme。这一条不只是为了拦拼错的输入 ——
     * 后端会拿这个地址去发一次真实的出站请求（"测试连接"），如果放行任意 scheme，
     * 就等于给登录用户一个"让服务器按我给的字符串发请求"的开关。
     * 本系统是单租户内网平台，登录用户本来就能访问内网，所以这条的风险等级是**低**，
     * 但把危险面从"任意 scheme / 任意长度"收窄到"http(s) 且 512 字符以内"几乎没有成本。
     *
     * <p>长度限 255，**与 DDL 的 {@code VARCHAR(255)} 一致**。原先写 512（想着"给服务层规整
     * 之前留余量"）是我算错了：那样校验放行、插入时才会撞列宽，在 MySQL 严格模式下是直接报错。
     * 校验上限必须 ≤ 列宽，这个耦合没法回避，那就让它显式地对齐，别留"看起来宽松、实际靠数据库兜底"的假象。
     */
    @NotBlank(message = "baseUrl 不能为空")
    @Size(max = 255, message = "baseUrl 过长")
    @Pattern(regexp = "^https?://.+$", message = "baseUrl 必须以 http:// 或 https:// 开头")
    private String baseUrl;

    /** 对话/生成模型标识。允许为空（用供应商默认模型）。 */
    @Size(max = 128, message = "chatModel 过长")
    private String chatModel;

    /** 新的 API Key。{@code null}/空 = 不改；见类注释。**不要打日志** */
    @Size(max = 512, message = "apiKey 过长")
    @ToString.Exclude
    private String apiKey;
}
