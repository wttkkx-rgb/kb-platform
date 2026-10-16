package com.itwangkai.kb.modules.aiconfig.service;

import com.itwangkai.kb.modules.aiconfig.dto.AiConfigSaveReq;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigTestReq;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigTestVO;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigVO;

/**
 * 「我的 AI 设置」：每个用户自己的 API Key、API 地址与对话模型。
 *
 * <p><b>整个接口族只有"我"这一个主体</b>：所有方法都不接受 userId 参数，
 * 归属一律取 {@code UserContext.currentUserId()}。这不是省事，而是这个模块的权限模型
 * 就是"谁登录谁改自己" —— 把它做成方法参数，等于给将来某次重构留下一个
 * "顺手把 userId 透传上去"的机会，而那种改动的越权后果（拿到别人的 Key）
 * 不会以异常的形式暴露出来。
 *
 * <p>{@code kb-ai} 起来之后需要读到这份配置（它才是真正调模型的那一方），
 * 那条链怎么走（Python 直连库自己解密 / 走 Java 的内部接口拿）属于待定项，
 * 记在 {@code docs/跨服务契约待定项.md}。**这里刻意不为它预留方法** ——
 * 没有调用方的方法没人测，等真要用的时候再按当时的形态加。
 */
public interface UserAiConfigService {

    /** 读我的配置。从未配置过时返回空态（不是 404）。**响应里永远没有明文 Key** */
    AiConfigVO get();

    /** 保存我的配置。{@code apiKey} 为空表示"不改"（见 {@link AiConfigSaveReq} 的类注释） */
    void save(AiConfigSaveReq req);

    /**
     * 清空我的 API Key（保留 provider / baseUrl / chatModel）。
     *
     * <p>为什么单独一个方法而不是靠 {@code save} 传空串：清空是破坏性且不可逆的
     * （明文只存在于用户脑子里），必须有一个**显式的、不会被顺手触发**的入口。
     */
    void clearApiKey();

    /** 用我的配置（或请求里临时覆盖的值）真发一次探测，验证凭据并列出可用模型 */
    AiConfigTestVO test(AiConfigTestReq req);
}
