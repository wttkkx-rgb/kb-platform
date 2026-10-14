package com.itwangkai.kb.modules.perm;

import com.itwangkai.kb.modules.kb.entity.KbGrant;
import com.itwangkai.kb.modules.kb.entity.KbInfo;
import com.itwangkai.kb.modules.perm.mapper.KbPermissionMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 权限级别的<b>字面量契约</b>：{@code modules/perm} 里手写的字符串必须与
 * {@code modules/kb} 实体的常量一致。
 *
 * <p><b>为什么需要这么个测试。</b> {@code KbPermissionServiceImpl} 刻意用字面量
 * （{@code "READ"} / {@code "WRITE"} / {@code "MANAGE"} / {@code "INTERNAL"}）
 * 而不是引用 {@code KbGrant.PERM_*} / {@code KbInfo.VISIBILITY_INTERNAL} ——
 * perm 是比 kb 更底层的判定层，让它反过来 import kb 的实体类方向不对
 * （见该类的 {@code LEVELS_AT_LEAST_READ} 注释）。这个取舍本身是对的，
 * 但它留下一个"改一边忘另一边"的口子，而后果是**权限悄悄变宽或变窄、不报错**：
 * 比如把 {@code KbGrant.PERM_MANAGE} 改成 {@code "ADMIN"}，
 * SQL 里的 {@code perm_level IN ('MANAGE')} 就再也匹配不上，
 * 所有被授 MANAGE 的人瞬间变成无权限 —— 而编译、启动、日志全都正常。
 *
 * <p>所以这里不管两边怎么写代码，只钉一件事：<b>值必须一样</b>。
 * 这是不跑容器的纯单元测试（毫秒级），因为它要守的东西不涉及任何运行时行为。
 *
 * <p>反过来，如果哪天决定"perm 就该直接引 KbGrant 的常量"，那这个测试可以删掉 ——
 * 删它是安全的，因为那时编译器会接管这件事。
 */
@DisplayName("权限级别字面量：perm 层与 kb 实体必须一一对应")
class PermLevelContractTest {

    @Test
    @DisplayName("perm 层手写的字面量 == KbGrant / KbInfo 的常量")
    void permLiteralsMatchKbEntityConstants() throws Exception {
        assertThat(KbGrant.PERM_READ).isEqualTo("READ");
        assertThat(KbGrant.PERM_WRITE).isEqualTo("WRITE");
        assertThat(KbGrant.PERM_MANAGE).isEqualTo("MANAGE");
        assertThat(KbInfo.VISIBILITY_INTERNAL).isEqualTo("INTERNAL");

        // 关键的一步：直接把实现类里那几个 private static 常量读出来比。
        // 只断言"实体的常量等于某个字符串"是不够的 —— 真正会写错的是 perm 这一侧。
        assertThat(privateString(impl(), "LEVEL_READ")).isEqualTo(KbGrant.PERM_READ);
        assertThat(privateString(impl(), "LEVEL_WRITE")).isEqualTo(KbGrant.PERM_WRITE);
        assertThat(privateString(impl(), "LEVEL_MANAGE")).isEqualTo(KbGrant.PERM_MANAGE);
        assertThat(privateString(impl(), "VISIBILITY_INTERNAL")).isEqualTo(KbInfo.VISIBILITY_INTERNAL);
    }

    /**
     * 反向检查：{@code KbPermissionServiceImpl} 里那个 {@code LEVEL_RANK} 的键
     * 必须**恰好**是这三个级别，不多不少。
     *
     * <p>为什么用反射而不是直接读那个私有 Map：这个测试要守的是"有人改了这个表"
     * 这件事本身，所以它必须独立于表的 API 去读它 —— 如果哪天有人把 {@code LEVEL_RANK}
     * 换成别的东西（比如改成按 {@code KbGrant} 常量做键），这个测试应当变红提醒你
     * "契约被动了"，而不是跟着一起改。
     *
     * <p>顺带钉住"不能靠字母序比大小"这件事的另一面：这里只检查**集合**，
     * 不检查数字大小 —— 数字只决定谁更宽，不影响契约。
     */
    @Test
    @DisplayName("LEVEL_RANK 的键集合 == 三个级别（用反射读私有字段，避免改成自证）")
    void levelRankKeysCoverExactlyTheThreeLevels() throws Exception {
        Object value = privateStatic(impl(), "LEVEL_RANK");
        assertThat(value).as("LEVEL_RANK 应当是 static 的").isNotNull();

        List<String> keys = new ArrayList<>(((java.util.Map<?, ?>) value).keySet().stream()
                .map(String::valueOf)
                .toList());
        keys.sort(String::compareTo);
        assertThat(keys)
                .as("LEVEL_RANK 的键变了：权限级别契约被动过，权限判定会悄悄错")
                .containsExactly("MANAGE", "READ", "WRITE");
    }

    /**
     * mapper 接口上必须存在批量取级别的那个方法。
     *
     * <p>这里只钉"它还在、签名没变"—— 列表页靠它避免 N+1，
     * 一旦有人把它删掉（比如觉得"用 canManage 循环一下也行"），
     * 单测/编译都不会报错，只有真机上列表变慢才发现。
     */
    @Test
    @DisplayName("KbPermissionMapper#selectPermLevels 的签名没被改掉")
    void mapperStillHasBatchLevelLookup() throws Exception {
        assertThat(KbPermissionMapper.class.getMethod("selectPermLevels",
                Long.class, Long.class, List.class, List.class))
                .as("批量取级别的方法没了 —— 列表页会退化成 N+1")
                .isNotNull();
    }

    private static Class<?> impl() throws ClassNotFoundException {
        return Class.forName("com.itwangkai.kb.modules.perm.service.impl.KbPermissionServiceImpl");
    }

    private static Object privateStatic(Class<?> owner, String name) throws Exception {
        Field f = owner.getDeclaredField(name);
        assertThat(Modifier.isStatic(f.getModifiers()))
                .as("{} 应当是 static 常量", name).isTrue();
        f.setAccessible(true);
        return f.get(null);
    }

    private static String privateString(Class<?> owner, String name) throws Exception {
        Object v = privateStatic(owner, name);
        assertThat(v).as("%s 不应该为 null", name).isNotNull();
        return String.valueOf(v);
    }
}
