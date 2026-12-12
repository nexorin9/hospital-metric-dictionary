package com.hospital.metricdict.prompt;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.Locale;

/**
 * 一次外发调用的<b>提示身份</b>：模板指针 + 本次拼装正文的 SHA-1。
 *
 * <p>两个指纹分工不同，缺一不可：
 * <ul>
 *   <li>{@code template} 的指纹回答「用的是第几版提示」——它是<b>版本身份</b>，
 *       同一版模板被反复调用时它恒定不变，可以直接当分组键统计某版提示跑了多少次；</li>
 *   <li>{@code promptDigest} 回答「这一次拼进请求体的整段提示是什么内容」——
 *       它把模板正文与列三元组、样例形态摘要一起算进去，因此它<b>逐次不同</b>，
 *       是判断「同一版提示下结果却变了」的依据。</li>
 * </ul>
 *
 * <p>只存指纹不存正文：两者都是 SHA-1，长度恒为 40 位十六进制，
 * 审计表全文检索提示原文必然零命中，这条是本轮验收的硬要求，不是风格偏好。
 */
public record PromptIdentity(PromptTemplateRef template, String promptDigest) {

    private static final int SHA1_HEX_LEN = 40;

    /** 本次外发根本没发出（未配置端点），提示身份留空。 */
    public static PromptIdentity none() {
        return new PromptIdentity(PromptTemplateRef.none(), PromptTemplateRef.EMPTY_FINGERPRINT);
    }

    public PromptIdentity {
        if (template == null) {
            template = PromptTemplateRef.none();
        }
        if (promptDigest == null || promptDigest.isBlank()) {
            promptDigest = PromptTemplateRef.EMPTY_FINGERPRINT;
        }
        promptDigest = promptDigest.toLowerCase(Locale.ROOT);
        if (!promptDigest.matches("[0-9a-f]{" + SHA1_HEX_LEN + "}")) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示正文摘要指纹不是 %d 位十六进制 SHA-1：%s", SHA1_HEX_LEN, promptDigest);
        }
    }

    /** 版本身份与逐次内容摘要是否都有。未发出请求时为 false。 */
    public boolean present() {
        return template.present() && !PromptTemplateRef.EMPTY_FINGERPRINT.equals(promptDigest);
    }

    /** 审计行上的一行摘要，不含任何提示明文。 */
    public String summary() {
        if (!present()) {
            return "提示身份未记录（本次未外发）";
        }
        return "%s 拼装指纹=%s".formatted(template.summary(), promptDigest.substring(0, 8));
    }
}