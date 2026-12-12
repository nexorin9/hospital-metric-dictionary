package com.hospital.metricdict.model;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.prompt.PromptIdentity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * 一次模型调用的审计行。字段只有「元数据」这一档：
 * 模型名、耗时、候选集大小、入参与出参的<b>摘要指纹</b>、是否降级、降级类别。
 *
 * <p><b>这里刻意没有 prompt 明文，也没有 api_key。</b> 列样例值虽然已经过
 * {@link com.hospital.metricdict.mapping.DeidentificationGuard} 形态筛查，但它仍然是
 * 院内报表的形态样本；把 prompt 原文写进一张长期留痕的审计表，等于在字典台账旁边
 * 再存一份明细样本，绕开了「样例只是给人核形态」这条既定边界。所以审计只留
 * SHA-1 摘要指纹：够用来回答「同一份入参两次调用是不是同一份」，
 * 不够用来还原任何一条样例值——这是刻意的取舍，不是没记全。
 *
 * <p>对应地 {@link #assertNoPlaintext} 在落库前做一次反向校验：
 * 把这一行所有文本字段拼起来，逐条比对本次调用的敏感片段，
 * 命中即拒写。审计表是最后一道可以复算的地方，宁可写不进去，也不能让人从审计里捞出明细。
 */
public record ModelCallAudit(
        long auditId,
        String gateway,
        String model,
        String viewName,
        int colOrdinal,
        String colName,
        Instant requestedAt,
        long latencyMs,
        int candidateCount,
        int promptChars,
        String inputDigest,
        String outputDigest,
        boolean degraded,
        ModelFailureKind failure,
        String failureDetail,
        ModelCallTrace trace) {

    /** 空内容的摘要指纹：调用根本没发出去时用它占位，保证两列恒非空、可比对。 */
    public static final String EMPTY_DIGEST = "0000000000000000000000000000000000000000";

    private static final int SHA1_HEX_LEN = 40;

    public ModelCallAudit {
        if (gateway == null || gateway.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "模型调用审计缺少 gateway 标识（端点来源），无法追溯是哪条对接线");
        }
        if (viewName == null || viewName.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "模型调用审计缺少 view_name，无法定位到具体报表列");
        }
        if (latencyMs < 0) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "模型调用耗时 %d ms 为负值，审计行不落库", latencyMs);
        }
        inputDigest = normalizeDigest(inputDigest, "入参");
        outputDigest = normalizeDigest(outputDigest, "出参");
        model = model == null ? "" : model;
        failureDetail = failureDetail == null ? "" : failureDetail;
        // 兜底：本行已经带着 view/colOrdinal/colName，三元组拼得出来，
        // 没有提示身份也只是「未外发」，不至于让调用链断在这里。
        trace = trace == null
                ? ModelCallTrace.unmapped(viewName + "#" + colOrdinal + "#" + (colName == null ? "" : colName),
                        PromptIdentity.none())
                : trace;
        if (degraded && failure == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "降级调用必须写明降级类别（超时 / 连不通 / 结构不合法 / 未配置），否则无法统计降级原因");
        }
        if (!degraded && failure != null && failure != ModelFailureKind.NOT_CONFIGURED) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "非降级调用不得带故障类别 %s，审计行不落库", failure.name());
        }
    }

    private static String normalizeDigest(String raw, String what) {
        if (raw == null || raw.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "模型调用审计缺少%s摘要指纹；明文不入审计表，只留 SHA-1", what);
        }
        String d = raw.toLowerCase(Locale.ROOT);
        if (!d.matches("[0-9a-f]{" + SHA1_HEX_LEN + "}")) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "模型调用审计的%s摘要指纹不是 %d 位十六进制 SHA-1：%s", what, SHA1_HEX_LEN, raw);
        }
        return d;
    }

    /** SHA-1 摘要指纹。入参出参都走这里，审计表因此永远拿不到明文。 */
    public static String digestOf(String content) {
        String text = content == null ? "" : content;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] out = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "JDK 缺少 SHA-1 实现，摘要指纹无法计算：%s", e.getMessage(), e);
        }
    }

    /**
     * 落库前的反向校验：这一行的任何文本字段都不得包含给定的敏感片段。
     *
     * <p>命中即拒写并报 {@code INVALID_FIELD}。宁可这一次调用没留下审计行，
     * 也不留一行能从审计里反推出样例值的记录——降级本身的信息量远小于明细泄露的信息量。
     */
    public void assertNoPlaintext(List<String> secrets) {
        if (secrets == null || secrets.isEmpty()) {
            return;
        }
        String row = allText();
        for (String s : secrets) {
            if (s == null || s.isBlank()) {
                continue;
            }
            if (row.contains(s)) {
                throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                        "模型调用审计行含入参明文片段，已拒绝落库（视图 '%s' 第 %d 列）：审计表只留摘要指纹",
                        viewName, colOrdinal);
            }
        }
    }

    /** 供测试与日志核对：把这一行摊平成一段可搜索文本。 */
    public String allText() {
        return String.join("|",
                String.valueOf(gateway), model, viewName, String.valueOf(colOrdinal),
                colName == null ? "" : colName, String.valueOf(requestedAt),
                String.valueOf(latencyMs), String.valueOf(candidateCount), String.valueOf(promptChars),
                inputDigest, outputDigest, String.valueOf(degraded),
                failure == null ? "" : failure.name(), failureDetail, trace.allText());
    }

    /** 人工核对用的一句话摘要，不含任何明文。 */
    public String summary() {
        return String.format("%s 第%d列 模型=%s 耗时=%dms 候选=%d 降级=%s(%s) 入参指纹=%s 出参指纹=%s %s",
                viewName, colOrdinal, model.isEmpty() ? "-" : model, latencyMs, candidateCount,
                degraded, failure == null ? "-" : failure.zh(),
                inputDigest.substring(0, 8), outputDigest.substring(0, 8), trace.summary());
    }

    /** 回放用的捷径：本行落到的口径码，未落到口径时为空串。 */
    public String caliberCode() {
        return trace.caliberCode();
    }

    /** 回放用的捷径：本行的列三元组（视图#序号#列名）。 */
    public String mappingId() {
        return trace.mappingId();
    }

    /** 回放用的捷径：本次外发用的是第几版提示。 */
    public PromptIdentity promptIdentity() {
        return trace.prompt();
    }
}
