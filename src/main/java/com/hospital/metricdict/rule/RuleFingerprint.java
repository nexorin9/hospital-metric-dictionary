package com.hospital.metricdict.rule;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 规则源码指纹。
 *
 * <p>对规则全文按 SHA-1 取十六进制摘要，作为编译缓存键与审计字段：
 * 规则改一个字，指纹就变，缓存自然失效，审计里也能追到「当时跑的是哪一版规则」。
 *
 * <p>这里用 SHA-1 是与参考实现的 {@code ScriptSource} 身份保持一致，
 * 用途是缓存键与版本标识，不是完整性防护，不承担对抗性场景。
 */
public final class RuleFingerprint {

    private RuleFingerprint() {
    }

    public static String sha1(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 未提供 SHA-1，无法计算规则指纹", e);
        }
    }

    /** 编译缓存键：扩展名 + 指纹，避免同名规则跨引擎互相顶掉。 */
    public static String cacheKey(String extension, String sourceText) {
        return extension + "@" + sha1(sourceText);
    }
}