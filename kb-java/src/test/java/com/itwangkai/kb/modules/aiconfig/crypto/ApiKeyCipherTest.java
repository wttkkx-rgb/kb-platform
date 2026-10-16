package com.itwangkai.kb.modules.aiconfig.crypto;

import com.itwangkai.kb.config.properties.AiProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ApiKeyCipher} 的纯单测：不需要 Spring、不需要数据库、不需要桩服务。
 *
 * <p><b>为什么这一层要单独立一个类</b>：加解密是整套设计里唯一"错了会静默泄密"的地方。
 * 走真容器测它，失败信息会是一句"40006 尚未配置"，看不出到底是 IV 复用、AAD 写错
 * 还是密钥没对上；而且那几条关键性质（同一明文两次密文不同、密文挪到别人那一行解不开）
 * 在 HTTP 层面根本没有对应的观测点。这里直接对组件下手。
 *
 * <p>断言里刻意带上<b>具体数值</b>（密文长度 = 12 + 明文字节数 + 16、打码结果的完整字符串），
 * 而不是"长度大于 0""包含星号"这种。前者能钉住格式，后者在实现退化时照样绿。
 */
@DisplayName("ApiKeyCipher：AES-256-GCM 加解密、AAD 绑定、打码与密钥自检")
class ApiKeyCipherTest {

    private static final long USER_ZHANGSAN = 2L;
    private static final long USER_LISI = 3L;

    private static final String KEY_20 = "sk-abcdefghij3f2a";

    /** 32 字节随机密钥的 base64（明文不重要，长度必须是 32 字节） */
    private static final String VALID_CRYPTO_KEY = base64OfBytes(32);

    // ==================================================================
    // 一、加解密往返
    // ==================================================================

    @Test
    @DisplayName("加密后再解密拿回原文；密文长度 = 12(IV) + 明文字节数 + 16(标签)")
    void roundTrip() {
        ApiKeyCipher cipher = cipher();

        String encrypted = cipher.encrypt(KEY_20, USER_ZHANGSAN);

        assertThat(cipher.decrypt(encrypted, USER_ZHANGSAN)).isEqualTo(KEY_20);
        assertThat(Base64.getDecoder().decode(encrypted))
                .as("长度不对说明 IV / 标签有一处没按约定拼进去")
                .hasSize(12 + KEY_20.getBytes(StandardCharsets.UTF_8).length + 16);
    }

    @Test
    @DisplayName("★ 同一把 Key 加密两次得不同的密文（IV 随机），但都能解回原文")
    void sameCiphertextNeverRepeats() {
        ApiKeyCipher cipher = cipher();

        String first = cipher.encrypt(KEY_20, USER_ZHANGSAN);
        String second = cipher.encrypt(KEY_20, USER_ZHANGSAN);

        // 这一条是 GCM 的性命关天之处：同一密钥下复用 IV 会泄漏明文异或值，
        // 甚至能反推出认证密钥。密文相同 = IV 相同 = 固定 IV，属于灾难性误用。
        assertThat(first)
                .as("两次密文相同 —— IV 没有随机，或者被缓存了")
                .isNotEqualTo(second);
        assertThat(cipher.decrypt(first, USER_ZHANGSAN)).isEqualTo(KEY_20);
        assertThat(cipher.decrypt(second, USER_ZHANGSAN)).isEqualTo(KEY_20);
    }

    @Test
    @DisplayName("中文/长 Key 也能往返（按 UTF-8 字节数算，不是字符数）")
    void roundTripWithNonAscii() {
        ApiKeyCipher cipher = cipher();
        String key = "密钥-测试-1234567890-abcdef";

        String encrypted = cipher.encrypt(key, USER_ZHANGSAN);

        assertThat(cipher.decrypt(encrypted, USER_ZHANGSAN)).isEqualTo(key);
    }

    // ==================================================================
    // 二、完整性：篡改与搬移都要解不开
    // ==================================================================

    @Test
    @DisplayName("★ 密文被改一个字节 → 解密失败（GCM 标签挡住了，不是解出一段垃圾）")
    void tamperedCiphertextFailsToDecrypt() {
        ApiKeyCipher cipher = cipher();
        String encrypted = cipher.encrypt(KEY_20, USER_ZHANGSAN);

        byte[] raw = Base64.getDecoder().decode(encrypted);
        raw[raw.length - 1] ^= 0x01;   // 动最后一个字节（在标签区里）
        String tampered = Base64.getEncoder().encodeToString(raw);

        assertThatThrownBy(() -> cipher.decrypt(tampered, USER_ZHANGSAN))
                .as("CBC 在这里会解出一段垃圾明文，而垃圾明文会被当成 Key 发到第三方去")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("★ AAD 绑了 userId：A 的密文搬到 B 那一行解不开（而不是 B 用上 A 的 Key）")
    void ciphertextIsBoundToItsOwner() {
        ApiKeyCipher cipher = cipher();
        String encrypted = cipher.encrypt(KEY_20, USER_ZHANGSAN);

        assertThat(cipher.decrypt(encrypted, USER_ZHANGSAN)).isEqualTo(KEY_20);
        assertThatThrownBy(() -> cipher.decrypt(encrypted, USER_LISI))
                .as("换了 userId 还能解开 —— AAD 没生效，密文可以在用户之间搬移")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("换了主密钥 → 老密文解不开（这是'用户得重填一次'那条提示的由来）")
    void rotatingMasterKeyBreaksOldCiphertext() {
        String encrypted = cipher().encrypt(KEY_20, USER_ZHANGSAN);

        // 换一把**内容不同但长度也合法**的密钥：否则这里红的原因会变成"密钥不合法"，
        // 而不是"密钥变了" —— 断言看起来一样，实际测的是另一件事。
        assertThatThrownBy(() -> cipher(base64OfBytes(32, 1)).decrypt(encrypted, USER_ZHANGSAN))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("长度不合法（不足 IV + 标签）→ 报'格式不对'，而不是笼统的认证失败")
    void tooShortCiphertextIsRejectedExplicitly() {
        ApiKeyCipher cipher = cipher();

        // 27 字节：只比 IV+标签 少 1。这种数据不可能是本类写出来的，
        // 早点说"格式不对"比让 GCM 抛 AEADBadTagException 更好定位。
        assertThatThrownBy(() -> cipher.decrypt(Base64.getEncoder().encodeToString(new byte[27]), USER_ZHANGSAN))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("长度不合法");
    }

    @Test
    @DisplayName("要加密空 Key → 直接拒绝（空 Key 的语义是'没配置'，用列置 NULL 表达）")
    void encryptingBlankKeyIsRejected() {
        ApiKeyCipher cipher = cipher();

        assertThatThrownBy(() -> cipher.encrypt(null, USER_ZHANGSAN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encrypt("", USER_ZHANGSAN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encrypt("   ", USER_ZHANGSAN)).isInstanceOf(IllegalArgumentException.class);
    }

    // ==================================================================
    // 三、打码
    // ==================================================================

    @Test
    @DisplayName("打码保留前 3 后 4，中间固定四颗星")
    void maskKeepsPrefixAndSuffix() {
        assertThat(cipher().mask(KEY_20)).isEqualTo("sk-****3f2a");
        // 前后空白先 trim 再打码：用户从别处粘贴时常常带一个尾空格
        assertThat(cipher().mask("  " + KEY_20 + " ")).isEqualTo("sk-****3f2a");
    }

    @Test
    @DisplayName("短于 12 位整串打掉（不留任何字符），空白返回 null")
    void maskBoundaries() {
        ApiKeyCipher cipher = cipher();

        // 11 位：留前 3 后 4 就等于漏了 7/11，宁可一个字符都不给
        assertThat(cipher.mask("abcdefghijk")).isEqualTo("****");
        // 12 位是分界点，正好不打整串
        assertThat(cipher.mask("abcdefghijkl")).isEqualTo("abc****ijkl");

        assertThat(cipher.mask(null)).isNull();
        assertThat(cipher.mask("")).isNull();
        assertThat(cipher.mask("   ")).isNull();
    }

    @Test
    @DisplayName("打码结果不是密文 —— 谁也解不出来（防'前端把打码值当 Key 回传'这类误用）")
    void maskedValueIsNotDecryptable() {
        ApiKeyCipher cipher = cipher();
        String masked = cipher.mask(KEY_20);

        assertThatThrownBy(() -> cipher.decrypt(masked, USER_ZHANGSAN))
                .isInstanceOf(RuntimeException.class);
    }

    // ==================================================================
    // 四、主密钥自检（fail-fast）
    // ==================================================================

    @Test
    @DisplayName("★ 缺 kb.ai.crypto-key → 构造就失败，报错点名这个配置项")
    void missingCryptoKeyFailsFast() {
        AiProperties props = props();
        props.setCryptoKey(null);

        assertThatThrownBy(() -> new ApiKeyCipher(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kb.ai.crypto-key");
    }

    @Test
    @DisplayName("crypto-key 不是合法 base64 / 解出来不是 32 字节 → 同样失败，不做自动补齐")
    void malformedCryptoKeyFailsFast() {
        AiProperties notBase64 = props();
        notBase64.setCryptoKey("这不是-base64!!!");
        assertThatThrownBy(() -> new ApiKeyCipher(notBase64))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kb.ai.crypto-key");

        // 16 字节：能解码，但 AES-256 要 32 字节。补齐/截断会把配置事故变成静默的弱密钥。
        AiProperties tooShort = props();
        tooShort.setCryptoKey(base64OfBytes(16));
        assertThatThrownBy(() -> new ApiKeyCipher(tooShort))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 字节");
    }

    @Test
    @DisplayName("★ 回归：validate() 只管出站调用四项，主密钥交给 validateCryptoKey() 单独管")
    void validateDoesNotRequireCryptoKey() {
        AiProperties props = props();
        props.setCryptoKey(null);

        // 这条是给一次真实回归钉的钉子：主密钥的校验原先写在 validate() 里，
        // 而 validate() 由 RestClientConfig 调用 —— 结果 AiRestClientConfigTest 与
        // AiClientContractTest 里那些"只挂 RestClientConfig"的装配（它们用
        // ApplicationContextRunner 起最小上下文，与加密毫无关系）全部起不来，一次红了 15 条。
        // 如果有人再把 validateCryptoKey() 挪回 validate()，这里立刻变红。
        assertThatCode(props::validate).doesNotThrowAnyException();

        // 而它单独调用时该拦就拦
        assertThatThrownBy(props::validateCryptoKey)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kb.ai.crypto-key");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    private static ApiKeyCipher cipher() {
        return cipher(VALID_CRYPTO_KEY);
    }

    private static ApiKeyCipher cipher(String cryptoKey) {
        AiProperties props = props();
        props.setCryptoKey(cryptoKey);
        return new ApiKeyCipher(props);
    }

    /** 带合法 baseUrl 的属性对象（validate() 还要看 baseUrl 与三个超时，默认值都是正的） */
    private static AiProperties props() {
        AiProperties props = new AiProperties();
        props.setBaseUrl("http://127.0.0.1:18000");
        props.setCryptoKey(VALID_CRYPTO_KEY);
        return props;
    }

    /** 产出 n 字节可打印内容再 base64 —— 内容无所谓，长度是唯一要紧的事 */
    private static String base64OfBytes(int n) {
        return base64OfBytes(n, 0);
    }

    /** @param shift 起始字母的偏移，用来生成"另一把同样合法的密钥" */
    private static String base64OfBytes(int n, int shift) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append((char) ('a' + ((i + shift) % 26)));
        }
        return Base64.getEncoder().encodeToString(sb.toString().getBytes(StandardCharsets.UTF_8));
    }
}
