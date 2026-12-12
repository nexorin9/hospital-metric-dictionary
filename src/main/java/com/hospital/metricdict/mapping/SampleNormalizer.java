package com.hospital.metricdict.mapping;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * 样例值归一化与指纹计算。归一化规则是固定的、可复算的：
 *
 * <ol>
 *   <li>去首尾空白，并把样例内部的连续空白折叠成单个空格；</li>
 *   <li>全角字符转半角（全角空格 / 全角字母数字 / 全角标点），否则
 *       同一个枚举值在两种编码下会算出两个指纹；</li>
 *   <li>统一转小写（中文样例不受影响，英文枚举值受影响）；</li>
 *   <li>逐条样例之间用 ASCII 分隔符 SOH（{@code SAMPLE_SEPARATOR}）连接，
 *       保证 {@code ["a b","c"]} 与 {@code ["a","b c"]} 不会撞成同一个指纹。</li>
 * </ol>
 *
 * <p>指纹取 SHA-1（十六进制小写）：这里只要一个稳定的形态标识位，
 * 不承担任何安全性职责——去标识化守卫在指纹之前已经跑过。
 */
public final class SampleNormalizer {

    private SampleNormalizer() {
    }

    /** 全角 ASCII 区（U+FF01..U+FF5E）→ 半角；全角空格 U+3000 → 半角空格。 */
    public static String toHalfWidth(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '　') {
                sb.append(' ');
            } else if (ch >= '！' && ch <= '～') {
                sb.append((char) (ch - 0xFEE0));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /** 单条样例归一化：全半角 → 去首尾空白 → 折叠内部连续空白 → 小写。 */
    public static String normalizeOne(String raw) {
        if (raw == null) {
            return "";
        }
        String half = toHalfWidth(raw);
        StringBuilder sb = new StringBuilder(half.length());
        boolean lastBlank = false;
        for (int i = 0; i < half.length(); i++) {
            char ch = half.charAt(i);
            boolean blank = Character.isWhitespace(ch);
            if (blank) {
                if (!lastBlank && sb.length() > 0) {
                    sb.append(' ');
                }
            } else {
                sb.append(ch);
            }
            lastBlank = blank;
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == ' ') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString().toLowerCase(java.util.Locale.ROOT);
    }

    /** 归一化整列样例，保持登记顺序（样例顺序本身是形态的一部分，不去重不排序）。 */
    public static List<String> normalizeAll(List<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String one : raw) {
            out.add(normalizeOne(one));
        }
        return out;
    }

    /** 归一化整列后算 SHA-1 指纹（十六进制小写）。 */
    /** 逐条样例之间的分隔符：ASCII SOH，正常样例值里不会出现。 */
    public static final String SAMPLE_SEPARATOR = String.valueOf((char) 0x01);

    public static String fingerprint(List<String> rawSamples) {
        return sha1(String.join(SAMPLE_SEPARATOR, normalizeAll(rawSamples)));
    }

    /** 直接对已归一化文本取指纹，便于测试复算。 */
    public static String sha1(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-1 是 JDK 必备算法；真缺了说明运行环境坏了，不静默降级成不校验
            throw new IllegalStateException("当前 JRE 不支持 SHA-1，无法计算样例值指纹", e);
        }
    }
}