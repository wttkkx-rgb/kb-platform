package com.itwangkai.kb.modules.kb.support;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 知识库 {@code code}（英文标识）的生成与规范化。
 *
 * <p>单独一个类，是因为"自动生成"这件事有两条容易被忽略的约束：
 * <ol>
 *   <li><b>必须落在 {@code ^[a-z0-9_-]{2,32}$} 里。</b> {@code code} 是要传给 Python 侧、
 *       可能出现在 URL 或文件键里的标识，不能带中文、空格、大写。直接用名称生成是行不通的
 *       —— 名称基本是中文，转拼音要引第三方库，还免不了重名。</li>
 *   <li><b>必须可重复生成、且不依赖时间。</b> 不用「毫秒时间戳」当 code：
 *       它唯一性靠运气（同一毫秒两次创建就撞），而且会泄漏创建时间。
 *       这里用固定前缀 + 随机后缀，撞了就重试（见 {@code KbServiceImpl#create}），
 *       真的连撞几次会明确报错，而不是静默写进去一个重复 code。</li>
 * </ol>
 *
 * <p><b>表上没有给 {@code code} 建唯一索引</b>（V1 里只有 {@code idx_code}），
 * 所以"不重复"完全靠服务层。这带来的一个已知后果：并发创建理论上可能同时通过
 * 检查并写入同一个 code。当前阶段接受（创建是低频操作，且 code 冲突不影响
 * 权限与检索，只影响按 code 定位库），真要收紧得加唯一索引 + 捕获重复键异常，
 * 而那会和逻辑删除列冲突（见 §3.3 的说明）。
 */
public final class KbCodes {

    /** 文档 §3.3.1 规定的格式。两边（DTO 注解、Service 校验）都引用这里，避免写两遍写歪 */
    public static final String PATTERN = "^[a-z0-9_-]{2,32}$";

    /** 生成出来的 code 形如 {@code kb_a1b2c3d4}：固定前缀 + 8 位随机 */
    private static final String PREFIX = "kb_";
    private static final int RANDOM_LENGTH = 8;
    private static final char[] ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

    private KbCodes() {
    }

    /**
     * 生成一个候选 code。<b>不查重</b> —— 查重由调用方做（它才拿得到 Mapper）。
     */
    public static String generate() {
        StringBuilder sb = new StringBuilder(PREFIX.length() + RANDOM_LENGTH);
        sb.append(PREFIX);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < RANDOM_LENGTH; i++) {
            sb.append(ALPHABET[random.nextInt(ALPHABET.length)]);
        }
        return sb.toString();
    }

    /**
     * 规范化调用方传来的 code：空白 → {@code null}（表示"没传，请生成"），
     * 否则去空白。
     *
     * <p>把空串归一成 {@code null} 是必要的：DTO 上为了友好允许空串通过，
     * 到这里要变成同一种语义。不归一的话空串会被当成"用户想用空 code"，
     * 而空字符串又不满足正则 —— 会出现"校验放过去了、写入时才炸"。
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }
}
