package com.itwangkai.kb.modules.aiconfig.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.itwangkai.kb.ai.AiCredential;
import com.itwangkai.kb.common.context.UserContext;
import com.itwangkai.kb.common.exception.BizException;
import com.itwangkai.kb.common.result.ResultCode;
import com.itwangkai.kb.common.util.TimeFormat;
import com.itwangkai.kb.modules.aiconfig.crypto.ApiKeyCipher;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigSaveReq;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigTestReq;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigTestVO;
import com.itwangkai.kb.modules.aiconfig.dto.AiConfigVO;
import com.itwangkai.kb.modules.aiconfig.entity.UserAiConfig;
import com.itwangkai.kb.modules.aiconfig.mapper.UserAiConfigMapper;
import com.itwangkai.kb.modules.aiconfig.probe.AiEndpointProbe;
import com.itwangkai.kb.modules.aiconfig.service.UserAiConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * {@link UserAiConfigService} 的实现。
 *
 * <p>刻意<b>不加 {@code @Transactional}</b>：每个方法都只碰一行、且没有跨表动作，
 * 加事务只会多一个"什么时候会回滚"的思考成本。（与 {@code AuthServiceImpl#changePassword}
 * 不加事务是同一个理由。）
 *
 * <h2>UPDATE 一律走 LambdaUpdateWrapper，不用 updateById</h2>
 * <p>因为 MyBatis-Plus 的 {@code updateById} 默认策略是 {@code NOT_NULL}：
 * <b>实体里为 null 的字段根本不会进 SET 子句</b>。而本表有两个字段"置空"是正常操作 ——
 * {@code api_key_cipher} / {@code api_key_hint}（清空 Key）和 {@code chat_model}
 * （改回"用供应商默认模型"）。用 {@code updateById} 的话，把字段设成 null 再 update，
 * SQL 里压根没有这一列，数据库那一列**原地不动** —— 表现为"点了清空，刷新还在"，
 * 而且不报任何错。这种静默失效比抛异常难查得多，所以这里统一用
 * {@code lambdaUpdate().set(...)} 显式列出每一个要写的列。
 *
 * <p>顺带一个好处：{@code updatedAt} 因此不会被写进 SET，MySQL 的
 * {@code ON UPDATE CURRENT_TIMESTAMP(3)} 能正常触发。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserAiConfigServiceImpl implements UserAiConfigService {

    private final UserAiConfigMapper mapper;
    private final ApiKeyCipher cipher;
    private final AiEndpointProbe probe;

    @Override
    public AiConfigVO get() {
        UserAiConfig row = findByUserId(UserContext.currentUserId());
        if (row == null) {
            return AiConfigVO.empty();
        }
        // 注意：这里**不碰 apiKeyCipher**，连解密都不做。
        // 「读接口不接触明文」是一条能一句话说清的规矩，比"只在某些分支不解密"可靠。
        return new AiConfigVO(
                row.getProvider(),
                row.getBaseUrl(),
                row.getChatModel(),
                StringUtils.hasText(row.getApiKeyCipher()),
                row.getApiKeyHint(),
                TimeFormat.iso(row.getUpdatedAt()));
    }

    @Override
    public void save(AiConfigSaveReq req) {
        long userId = UserContext.currentUserId();
        String baseUrl = normalizeBaseUrl(req.getBaseUrl());

        UserAiConfig row = findByUserId(userId);
        boolean insert = row == null;
        if (insert) {
            row = new UserAiConfig();
            row.setUserId(userId);
        }
        row.setProvider(req.getProvider().trim());
        row.setBaseUrl(baseUrl);
        // chatModel 允许为空（= 用供应商默认模型）。所以这里不 trim 出一个空串，
        // 显式归一成 null —— 库里存空串和存 NULL 会让"有没有选模型"变成两个判断。
        row.setChatModel(StringUtils.hasText(req.getChatModel()) ? req.getChatModel().trim() : null);

        // 【这里是最敏感的一段】apiKey 为空 = 不改。理由见 AiConfigSaveReq 的类注释：
        // 前端拿不到明文（只拿到打码值），如果"空"被解释成"清空"，那么任何一次
        // "只改模型名"的保存都会顺手把 Key 抹掉，而用户完全看不出来。
        boolean keyChanged = StringUtils.hasText(req.getApiKey());
        if (keyChanged) {
            String plain = req.getApiKey().trim();
            row.setApiKeyCipher(cipher.encrypt(plain, userId));
            row.setApiKeyHint(cipher.mask(plain));
        }

        if (insert) {
            mapper.insert(row);
        } else {
            updateRow(row);
        }
        // 日志只带"改没改 Key"这个布尔，不带任何一段 Key —— 无论明文还是密文。
        log.info("保存 AI 配置 userId={} provider={} baseUrl={} chatModel={} 是否更新Key={}",
                userId, row.getProvider(), baseUrl, row.getChatModel(), keyChanged);
    }

    @Override
    public void clearApiKey() {
        long userId = UserContext.currentUserId();
        UserAiConfig row = findByUserId(userId);
        if (row == null || !StringUtils.hasText(row.getApiKeyCipher())) {
            // 幂等：没配过 / 已经清过了，都算成功。
            // 报 404 或 400 只会让前端多写一个分支，而用户的意图已经达成了。
            log.debug("清空 API Key：本来就没有，按成功处理 userId={}", userId);
            return;
        }
        row.setApiKeyCipher(null);
        row.setApiKeyHint(null);
        updateRow(row);
        log.info("已清空该用户的 API Key userId={}", userId);
    }

    @Override
    public AiConfigTestVO test(AiConfigTestReq req) {
        long userId = UserContext.currentUserId();
        UserAiConfig row = findByUserId(userId);

        // ---- 地址：请求体优先（支持"还没保存就先测"），否则回落到库里已保存的 ----
        String baseUrl;
        if (StringUtils.hasText(req.getBaseUrl())) {
            baseUrl = normalizeBaseUrl(req.getBaseUrl());
        } else if (row != null && StringUtils.hasText(row.getBaseUrl())) {
            baseUrl = row.getBaseUrl();
        } else {
            throw new BizException(ResultCode.AI_NOT_CONFIGURED,
                    "还没配置 API 地址，请先填写 baseUrl 再测试");
        }

        // ---- Key：同上。请求体里带了明文就用它，否则解密库里那份 ----
        String plainKey;
        if (StringUtils.hasText(req.getApiKey())) {
            plainKey = req.getApiKey().trim();
        } else if (row != null && StringUtils.hasText(row.getApiKeyCipher())) {
            plainKey = decryptOrThrow(row, userId);
        } else {
            throw new BizException(ResultCode.AI_NOT_CONFIGURED,
                    "还没配置 API Key，请在下方填写后再测试");
        }

        AiEndpointProbe.ProbeResult result = probe.listModels(baseUrl, plainKey);
        return new AiConfigTestVO(result.models(), result.latencyMs(), baseUrl, result.message());
    }

    @Override
    public AiCredential credential() {
        long userId = UserContext.currentUserId();
        UserAiConfig row = findByUserId(userId);
        if (row == null) {
            // 没配过。这里只记 debug：问答时每条消息都会走一次，
            // INFO 级别的"某用户没配 Key"在日志里等于噪音，而且它不是异常
            log.debug("取凭据：该用户没有 AI 配置，本轮不代传（由 kb-ai 用系统级配置）userId={}", userId);
            return AiCredential.none();
        }
        // 解密只在"真有密文"时才做。允许 baseUrl + model 而没 Key（本地推理服务就是这种），
        // 所以不能因为 apiKeyCipher 为空就整份作废
        String plainKey = StringUtils.hasText(row.getApiKeyCipher()) ? decryptOrThrow(row, userId) : "";
        AiCredential credential = AiCredential.of(plainKey, row.getBaseUrl(), row.getChatModel());
        // 日志走 AiCredential#toString（只有 baseUrl / model / "有 Key"），不打 Key 的任何片段 ——
        // 连打码值都不打：要认"是哪一把"看 api_key_hint，那是专门为展示生成的
        log.debug("取凭据 userId={} {}", userId, credential);
        return credential;
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    /**
     * 按 user_id 取那一行。
     *
     * <p>用 {@code selectOne} 而不是 {@code selectList().get(0)}：库里没有 UNIQUE 索引
     * （理由见 V5），所以理论上可能出现两行 —— 那种情况下 {@code selectOne} 会抛
     * {@code TooManyResultsException}，**这正是我们想要的行为**：它会变成一个看得见的
     * 500，而不是"随机读到其中一行、配置时有时无"这种查不出来的怪事。
     */
    private UserAiConfig findByUserId(long userId) {
        return mapper.selectOne(Wrappers.<UserAiConfig>lambdaQuery()
                .eq(UserAiConfig::getUserId, userId));
    }

    /** 显式列出每个要写的列 —— 见类注释里"为什么不用 updateById"。 */
    private void updateRow(UserAiConfig row) {
        mapper.update(null, Wrappers.<UserAiConfig>lambdaUpdate()
                .eq(UserAiConfig::getId, row.getId())
                .set(UserAiConfig::getProvider, row.getProvider())
                .set(UserAiConfig::getBaseUrl, row.getBaseUrl())
                .set(UserAiConfig::getChatModel, row.getChatModel())
                .set(UserAiConfig::getApiKeyCipher, row.getApiKeyCipher())
                .set(UserAiConfig::getApiKeyHint, row.getApiKeyHint()));
    }

    /**
     * 规整 baseUrl：去首尾空白、**去掉尾部斜杠**。
     *
     * <p>为什么要去尾斜杠：探测时拼的是 {@code baseUrl + "/models"}，
     * 用户填 {@code https://api.x.com/v1/} 会拼成 {@code .../v1//models}。
     * 有些网关宽容，有些直接 404 —— 而 404 会被解释成"这个地址没有模型列表接口"，
     * 用户于是去质疑自己的 Key 或地址，实际只是多了一个斜杠。
     * 在这里归一，下游（包括将来写给 kb-ai 的地址）就都是同一个形状。
     *
     * <p>反复去尾斜杠是刻意的：{@code .../v1//} 也要能收敛到 {@code .../v1}。
     * 同时校验 scheme 与"去完之后还剩东西"——{@code "http://"} 这种值能过
     * {@code @Pattern}（它就是 {@code https?://} 后面跟着至少一个字符的斜杠），
     * 但去完斜杠就只剩 scheme 了，必须拦掉，否则 {@code URI.create("http://")} 会在
     * 更深的地方抛一个与"你少填了主机名"毫无关系的异常。
     */
    private static String normalizeBaseUrl(String raw) {
        String value = raw.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            throw new BizException(ResultCode.PARAM_INVALID, "baseUrl 必须以 http:// 或 https:// 开头");
        }
        String afterScheme = value.substring(value.indexOf("://") + 3);
        if (afterScheme.isBlank()) {
            throw new BizException(ResultCode.PARAM_INVALID, "baseUrl 缺少主机名，例如 https://api.deepseek.com/v1");
        }
        return value;
    }

    /**
     * 解密已保存的 Key；失败时翻译成"请重新填写"。
     *
     * <p>复用 {@code AI_NOT_CONFIGURED(40006)} 而不是为"解密失败"单开一个码：
     * 对用户来说这两种情况的**动作完全一样**（去设置里重新填一遍 Key），
     * 前端也因此只需要一个分支。区别只体现在文案上。
     *
     * <p>日志里刻意只打异常类型、不打密文 —— 密文本身虽然解不开，但它 +
     * 泄露的主密钥就等于明文，没有任何理由把它写进日志。
     */
    private String decryptOrThrow(UserAiConfig row, long userId) {
        try {
            return cipher.decrypt(row.getApiKeyCipher(), userId);
        } catch (IllegalStateException e) {
            log.warn("解密已保存的 API Key 失败 userId={} 原因={}（主密钥被更换过？）",
                    userId, e.getMessage());
            throw new BizException(ResultCode.AI_NOT_CONFIGURED,
                    "已保存的 API Key 无法解密（服务端加密密钥可能被更换过），请重新填写一次");
        }
    }
}
