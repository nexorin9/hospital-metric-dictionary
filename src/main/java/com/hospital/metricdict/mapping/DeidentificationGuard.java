package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 样例值去标识化守卫。
 *
 * <p>报表导出列的样例值是为了让人核形态（这一列是金额还是枚举、日期带不带时分），
 * 不是为了留数据。但报表列天然会混进患者可识别明细：姓名与身份证同列、
 * 手机号做成了脱敏号但明文号还在另一列，一不小心就把一批患者信息写进了字典台账，
 * 而且字典台账是长期留痕的——写进去就等于长期保存。
 *
 * <p>因此这里做形态探测：命中疑似患者可识别明细（18 位身份证、11 位手机号、
 * 15 位老身份证、以及身份证/手机号被空格或连字符拆开的形态）时，
 * 整列拒绝入库并报 {@code SAMPLE_NOT_DEIDENTIFIED}，不做"只打码后继续"——
 * 打码规则一旦有人绕过，就等于没有守卫。
 */
public final class DeidentificationGuard {

    /** 18 位二代身份证（含末位 X）。 */
    private static final Pattern ID18 = Pattern.compile("^\\d{17}[0-9Xx]$");

    /** 15 位老身份证。 */
    private static final Pattern ID15 = Pattern.compile("^\\d{15}$");

    /** 11 位手机号；第二位必须是 3-9，排除掉长数字串误判。 */
    private static final Pattern MOBILE11 = Pattern.compile("^1[3-9]\\d{9}$");

    /** 出生日期片段（如样例里只剩 19850612 这类日期）。不拦——列样例里日期是常态。 */

    private DeidentificationGuard() {
    }

    /** 该样例值是否疑似患者可识别明细（只看值本身，不看列名）。 */
    public static boolean looksIdentifiable(String rawSample) {
        if (rawSample == null) {
            return false;
        }
        String v = SampleNormalizer.normalizeOne(rawSample);
        if (v.isEmpty()) {
            return false;
        }
        return ID18.matcher(v).matches()
                || ID15.matcher(v).matches()
                || MOBILE11.matcher(v).matches()
                || looksIdentifiableWithSeparators(v);
    }

    /**
     * 带分隔符的形态：把空格、连字符去掉后再判一次。
     * 导出列里常见的 {@code 3301 02 19850612 1234}、{@code 138-0013-8000} 就是靠这一层拦住。
     */
    private static boolean looksIdentifiableWithSeparators(String v) {
        String stripped = v.replaceAll("[\\s\\-]", "");
        if (stripped.equals(v) || stripped.isEmpty()) {
            return false;
        }
        return ID18.matcher(stripped).matches()
                || ID15.matcher(stripped).matches()
                || MOBILE11.matcher(stripped).matches();
    }

    /**
     * 整列守卫。任一条样例命中即拒绝整列，并报出视图、列与命中的样例条数——
     * 消息里不回显样例明文，避免错误日志本身成为泄露面。
     */
    public static void guardColumn(String viewName, String colName, List<String> sampleValues) {
        if (sampleValues == null || sampleValues.isEmpty()) {
            return;
        }
        int hits = 0;
        for (String v : sampleValues) {
            if (looksIdentifiable(v)) {
                hits++;
            }
        }
        if (hits > 0) {
            throw new DictionaryException(DictionaryErrorCode.SAMPLE_NOT_DEIDENTIFIED,
                    "报表视图 '%s' 列 '%s' 的样例值中 %d/%d 条疑似患者可识别明细（身份证或手机号形态），"
                            + "样例未脱敏，整列拒绝入库；请改为脱敏占位或去掉该列样例后重新登记",
                    viewName, colName, hits, sampleValues.size());
        }
    }
}