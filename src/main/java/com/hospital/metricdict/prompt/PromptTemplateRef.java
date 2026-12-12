package com.hospital.metricdict.prompt;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.Locale;

/**
 * 提示模板的<b>指针</b>：模板 id + 版本号 + 该版本正文的 SHA-1 指纹。
 *
 * <p>这是一条审计行里唯一允许出现的「提示身份」。它回答的是
 * <b>「当时用的是哪一版提示」</b>，而不是<b>「当时提示里写了什么」</b>——
 * 后者由 {@link PromptTemplate} 单独托管，且只对院内自维护的固定模板开放。
 *
 * <p>三段式是刻意分开的：{@code id} 定位是哪个模板（系统提示 / 用户提示模板），
 * {@code version} 定位这一模板的第几版，{@code fingerprint} 兜底
 * <b>「库外被人直接改过正文」</b>这种版本号会骗人的情况。
 * 复核人只对三段一致的一行认账：三段对不上，说明这一行不属于它自称的那版模板。
 */
public record PromptTemplateRef(String templateId, int version, String fingerprint) {

    public static final String EMPTY_FINGERPRINT = "0000000000000000000000000000000000000000";
    private static final int SHA1_HEX_LEN = 40;

    /** 未挂模板时的占位：版本 0 + 空指纹。版本 0 不是任何一版模板，读表时一眼可辨。 */
    public static PromptTemplateRef none() {
        return new PromptTemplateRef("", 0, EMPTY_FINGERPRINT);
    }

    public static PromptTemplateRef noneOf(String templateId) {
        return templateId == null || templateId.isBlank()
                ? none()
                : new PromptTemplateRef(templateId, 0, EMPTY_FINGERPRINT);
    }

    /** 从审计行读回：三列任一为空即按「未挂模板」处理，不因一行老数据把整次回放炸掉。 */
    public static PromptTemplateRef of(String templateId, int version, String fingerprint) {
        if (version <= 0 || templateId == null || templateId.isBlank()) {
            return noneOf(templateId);
        }
        return new PromptTemplateRef(templateId, version, fingerprint);
    }

    public PromptTemplateRef {
        if (version < 0) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示模板 '%s' 的版本号 %d 非法：版本从 1 开始，0 只作未挂模板的占位", templateId, version);
        }
        if (templateId == null || templateId.isBlank()) {
            // 未挂模板（版本 0）允许空 id；挂了模板就必须有 id。
            if (version > 0) {
                throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                        "提示模板版本 %d 缺少模板 id，审计行无法定位是哪一张提示模板", version);
            }
            templateId = "";
        }
        if (fingerprint == null || fingerprint.isBlank()) {
            if (version > 0) {
                throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                        "提示模板 '%s' 第 %d 版缺少 SHA-1 指纹，指纹缺失的模板版本不予采信",
                        templateId, version);
            }
            fingerprint = EMPTY_FINGERPRINT;
        }
        fingerprint = fingerprint.toLowerCase(Locale.ROOT);
        if (!fingerprint.matches("[0-9a-f]{" + SHA1_HEX_LEN + "}")) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示模板 '%s' 第 %d 版的指纹不是 %d 位十六进制 SHA-1：%s",
                    templateId, version, SHA1_HEX_LEN, fingerprint);
        }
    }

    public boolean present() {
        return version > 0;
    }

    /** 人工核对用的一行：模板 id / 版本 / 指纹前 8 位。 */
    public String summary() {
        if (!present()) {
            return "未挂提示模板";
        }
        return "%s v%d/%s".formatted(templateId, version, fingerprint.substring(0, 8));
    }
}