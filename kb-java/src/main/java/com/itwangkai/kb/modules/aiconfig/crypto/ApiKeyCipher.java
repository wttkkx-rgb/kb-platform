package com.itwangkai.kb.modules.aiconfig.crypto;

import com.itwangkai.kb.config.properties.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 用户 API Key 的加解密。落实在 {@code modules/aiconfig}，而不是 {@code common/} ——
 * 目前只有 AI 凭据需要加密，放到 common 会变成"看起来谁都能用的通用工具"，
 * 而通用工具的下场通常是被人拿去做别的事（比如加密一个本来该哈希的密码）。
 *
 * <h2>算法与存储格式</h2>
 * <p>AES-256-GCM，每条记录一个 <b>随机 12 字节 IV</b>。存的是
 * {@code base64(iv ‖ 密文 ‖ 16 字节认证标签)}，JCE 的 GCM 会把标签追加在密文之后，
 * 所以拼起来直接 base64 即可，不需要额外一列。
 *
 * <p><b>为什么用 GCM 而不是 CBC</b>：GCM 自带完整性校验（标签），密文被改过一个比特
 * 解密就会失败。CBC 没有认证，被篡改的密文解出来是一段垃圾明文，
 * 而这段垃圾可能被当成 API Key 发到第三方去 —— 那种失败方式比"解密报错"难查得多。
 *
 * <p><b>为什么 IV 要随机</b>：GCM 在同一个密钥下重复使用 IV 是灾难性的
 * （会泄漏明文异或值，甚至能被算出认证密钥）。固定 IV 是最常见也最致命的误用，
 * 所以这里每次加密都 {@code new SecureRandom().nextBytes}，绝不缓存、绝不复用。
 *
 * <p><b>为什么把 userId 当 AAD</b>：AAD（附加认证数据）参与认证但不加密，
 * 解密时必须一致。作用是把密文**绑到用户**上：有人若把 A 的 {@code api_key_cipher}
 * 搬到 B 那一行（需要写库权限），B 解密会直接失败，而不是"B 用上了 A 的 Key"。
 * 成本为零，顺带堵掉一类"密文搬移"的脏操作。
 *
 * <h2>这层加密的边界（别夸大它）</h2>
 * <p>主密钥在配置里（{@code kb.ai.crypto-key}），和数据库不在同一个地方。所以它防的是
 * <b>读侧</b>泄漏：库被备份/导出、有人顺手 {@code SELECT} 那张表、异常堆栈或 SQL 日志
 * 把凭据带出去。它<b>不防</b>已经能读到应用配置（或有本机读权限）的攻击者 ——
 * 那人能拿到密钥就能解密。要更进一步得把密钥交给 KMS，那是部署阶段的决定，
 * 现在引入只会多一个依赖而没有真实收益。
 *
 * <h2>明文不许出现在别处</h2>
 * <p>本类是<b>唯一</b>持有明文的组件，调用方（{@code UserAiConfigServiceImpl}）拿到明文后
 * 只做两件事：立刻加密入库，或立刻发一次探测请求。不要把明文塞进实体、DTO、
 * 日志或异常消息里 —— 一旦进了 {@code toString()}，迟早会出现在某一行的日志里。
 */
@Slf4j
@Component
public class ApiKeyCipher {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String KEY_ALGORITHM = "AES";

    /** GCM 推荐的 IV 长度（96 bit）。别改成 16 字节 —— 那会让 JCE 走另一条更慢的派生路径。 */
    private static final int IV_BYTES = 12;

    /** 认证标签长度。128 bit 是 GCM 的上限，也是 OpenSSL 等实现的默认值。 */
    private static final int TAG_BITS = 128;

    /**
     * 打码时保留的前缀长度与后缀长度。
     *
     * <p>3 + 4 是权衡的结果：前后各留一点，用户能在列表里认出"这是哪一把 Key"
     * （不同厂商前缀不同、同一厂商多把 Key 末四位不同），而拼不出完整值。
     * 长度不足 {@link #MIN_MASKABLE} 时**整串打掉**，不留任何字符 ——
     * 那种 Key 本来就不该存在，宁可提示信息少一点也不泄漏一半。
     */
    private static final int KEEP_PREFIX = 3;
    private static final int KEEP_SUFFIX = 4;
    private static final int MIN_MASKABLE = 12;

    private final SecretKeySpec secretKey;
    private final SecureRandom random = new SecureRandom();

    public ApiKeyCipher(AiProperties aiProperties) {
        // 构造时把两件配置校验跑完：出站那几项（validate）和主密钥（validateCryptoKey）。
        // 本类是 @Component，组件扫描一定会创建它 —— 所以"缺 kb.ai.crypto-key 就起不来"
        // 这条性质在这里落地，报错栈也正好指向真正用它的这个 Bean。
        // （validate() 里**没有**包含 validateCryptoKey()，理由写在 AiProperties 那边。）
        aiProperties.validate();
        aiProperties.validateCryptoKey();

        byte[] raw = Base64.getDecoder().decode(aiProperties.getCryptoKey().trim());
        this.secretKey = new SecretKeySpec(raw, KEY_ALGORITHM);
    }

    /**
     * 加密。{@code plain} 不允许为空 —— 空 Key 的语义是"没配置"，
     * 由调用方把 {@code api_key_cipher} 置 NULL 表达，不该在库里留一段"密文形式的空串"。
     *
     * @param userId 作为 AAD，绑定密文归属（见类注释）
     */
    public String encrypt(String plain, long userId) {
        if (!StringUtils.hasText(plain)) {
            throw new IllegalArgumentException("要加密的 API Key 不能为空；清空请走 clearApiKey");
        }
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(userId));
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));

            byte[] out = new byte[iv.length + sealed.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(sealed, 0, out, iv.length, sealed.length);
            return Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            // 走到这里说明 JRE 缺 AES/GCM（几乎不可能）或密钥长度不被支持。
            // 这是环境故障，不是用户输入问题，所以不做成业务码。
            throw new IllegalStateException("加密 API Key 失败，当前 JRE 是否支持 AES/GCM？", e);
        }
    }

    /**
     * 解密。
     *
     * <p>失败（换了主密钥、密文被改过、AAD 对不上）时抛 {@link IllegalStateException}，
     * 由调用方翻译成给用户看的提示。这里不自己翻译成业务码，是因为
     * 加密组件不该知道 HTTP 语义。
     */
    public String decrypt(String cipherText, long userId) {
        byte[] all = Base64.getDecoder().decode(cipherText);
        // 下限是 IV + 标签（12 + 16 = 28 字节）。卡在 IV 长度上是不够的：
        // 13~27 字节的数据同样不可能是本类写出来的东西，与其让 GCM 抛一个笼统的
        // "认证失败"，不如在这里就说清"这段数据根本不是我们存的格式"。
        if (all.length < IV_BYTES + TAG_BITS / 8) {
            throw new IllegalStateException("密文长度不合法（不足以容纳 IV 与认证标签）");
        }
        byte[] iv = new byte[IV_BYTES];
        System.arraycopy(all, 0, iv, 0, IV_BYTES);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(userId));
            byte[] plain = cipher.doFinal(all, IV_BYTES, all.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            // 刻意不带原始异常到业务层以外，也**不带明文/密文内容**：
            // AEADBadTagException 的消息本身不含数据，但保险起见不把它当 message 抛出去。
            throw new IllegalStateException("解密 API Key 失败（主密钥被换过？密文被改过？）", e);
        }
    }

    /**
     * 生成回显用的打码提示，例如 {@code sk-****3f2a}。**这不是密文，是可以出到响应里的**。
     *
     * <p>为什么不回显明文、为什么不回显"长度 + 前 6 位"：回显的目的只是让用户确认
     * "我填的是哪一把"，不是让他核对内容。多给一个字符就多一分拼出 Key 的可能，
     * 而 3+4 已经足够区分同一厂商下的多把 Key。
     *
     * <p>传空/空白返回 {@code null}：那是"用户没填"，不是"填了个空串"。
     */
    public String mask(String plain) {
        if (!StringUtils.hasText(plain)) {
            return null;
        }
        String v = plain.trim();
        if (v.length() < MIN_MASKABLE) {
            return "****";
        }
        return v.substring(0, KEEP_PREFIX) + "****" + v.substring(v.length() - KEEP_SUFFIX);
    }

    /** AAD 用 user_id 的十进制字符串。与 {@link #encrypt} 必须是同一套算法。 */
    private static byte[] aad(long userId) {
        return Long.toString(userId).getBytes(StandardCharsets.UTF_8);
    }
}
