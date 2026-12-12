package com.hospital.metricdict.caliber;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 变更依据的摘要（指纹）。审计只落指纹，不落规则源码或提示原文：
 * 源码进版本库、提示进模型注册表，审计表需要的是「当时依据的是哪一版」这一位可核对的锚。
 *
 * <p>用 SHA-256 前 16 个十六进制字符，足以定位一次变更的来源，又不把原文复制一份散落到审计里。
 */
public final class BasisDigest {

    public static final String KIND_RULE_FINGERPRINT = "RULE_FINGERPRINT";
    public static final String KIND_PROMPT_DIGEST = "PROMPT_DIGEST";
    public static final String KIND_MANUAL_NOTE = "MANUAL_NOTE";

    private BasisDigest() {
    }

    public static String of(String raw) {
        if (raw == null) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("本 JVM 不支持 SHA-256，无法生成变更依据指纹", e);
        }
    }

    /** 依据类型为 null 时按人工说明处理，保证审计行不留空依据。 */
    public static String kindOf(String kind) {
        return kind == null || kind.isBlank() ? KIND_MANUAL_NOTE : kind;
    }
}
