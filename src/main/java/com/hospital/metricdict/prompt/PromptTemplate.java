package com.hospital.metricdict.prompt;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * 一版提示模板：id + 版本 + 正文。正文的 SHA-1 指纹由本类算，不接受调用方自报。
 *
 * <p><b>与列样例值的边界要分清。</b>本类托管的是<b>院内自维护的固定系统提示</b>
 * （约束模型只能候选集内排序、不得输出诊断建议那一段），它是产品的一部分，
 * 本来就该随版本一起留档，否则事后无从判断「换没换提示」。
 * 真正不许落库的是<b>每次调用拼进去的列名与样例形态</b>——那部分由
 * {@code ModelCallMeta.promptDigest} 以摘要形式记录，本类不碰。
 *
 * <p>指纹算的是<b>正文原样</b>（UTF-8），不做换行归一：提示里多一个空格
 * 也是提示改动，回溯口径漂移时必须能看见这种改动，否则 diff 视图就成了摆设。
 */
public record PromptTemplate(String templateId, int version, String body) {

    private static final int SHA1_HEX_LEN = 40;

    public PromptTemplate {
        if (templateId == null || templateId.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "提示模板缺少模板 id，无法归入版本管理");
        }
        if (version < 1) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示模板 '%s' 的版本号 %d 非法：版本从 1 开始，不存在第 0 版模板", templateId, version);
        }
        if (body == null || body.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "提示模板 '%s' 第 %d 版正文为空，空模板不得进入版本管理", templateId, version);
        }
    }

    /** 第 1 版起一个新模板。 */
    public static PromptTemplate initial(String templateId, String body) {
        return new PromptTemplate(templateId, 1, body);
    }

    /** 同一模板的下一版；正文一字未改时直接拒收，避免版本号空涨一串无意义的历史。 */
    public PromptTemplate nextVersion(String newBody) {
        if (newBody == null || newBody.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "提示模板 '%s' 的第 %d 版正文为空，不允许生成新版本", templateId, version + 1);
        }
        if (newBody.equals(body)) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "提示模板 '%s' 第 %d 版正文与上一版逐字相同，不予生成新版本："
                            + "版本号只留给真正改过提示的场合，否则回溯时会分不清是哪次改动", templateId, version);
        }
        return new PromptTemplate(templateId, version + 1, newBody);
    }

    /** 该版本的 SHA-1 指纹（40 位小写十六进制）。每次调用现算，不缓存，避免正文被改后指纹失真。 */
    public String fingerprint() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] out = md.digest(body.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString().toLowerCase(Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "JDK 缺少 SHA-1 实现，提示模板指纹无法计算：%s", e.getMessage(), e);
        }
    }

    /** 该版本写进审计行的指针。 */
    public PromptTemplateRef ref() {
        return new PromptTemplateRef(templateId, version, fingerprint());
    }

    /** 正文行数，供 diff 视图定位改动位置。 */
    public int lineCount() {
        return body.lines().count() == 0 ? 1 : (int) body.lines().count();
    }

    public String summary() {
        return "%s v%d 指纹=%s 共%d行".formatted(templateId, version, fingerprint().substring(0, 8), lineCount());
    }

    static void requireSha1(String fingerprint, String what) {
        if (fingerprint == null || fingerprint.isBlank()
                || !fingerprint.toLowerCase(Locale.ROOT).matches("[0-9a-f]{" + SHA1_HEX_LEN + "}")) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "%s 不是 %d 位十六进制 SHA-1：%s", what, SHA1_HEX_LEN, fingerprint);
        }
    }
}