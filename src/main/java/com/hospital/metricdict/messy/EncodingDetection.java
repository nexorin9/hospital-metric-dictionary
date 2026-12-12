package com.hospital.metricdict.messy;

import java.nio.charset.Charset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次编码探测的完整结论，供界面展示与人工复核。
 *
 * <p>{@code mixedEncoding} 是这张表最要紧的一个字段：它为 true 时说明
 * 这份导出表不是单一编码——常见的成因是<b>表头模板和数据行由不同组件导出</b>
 * （模板还是老系统写的 GBK，数据行已经换成 UTF-8）。这种情况必须让上传的人看见，
 * 因为它直接提示「这份表本身就是拼出来的，后续核对列名时要多留一眼」。
 *
 * @param fileCharset      记录数最多的那个字符集（作为整表主编码展示）
 * @param bom              BOM 探测结论
 * @param mixedEncoding    是否出现一表多编码
 * @param recordsPerCharset 每种字符集解码成功的记录数（保持判定先后顺序）
 * @param charsetRule       每种字符集的判定依据（人可读）
 * @param totalRecords     参与判定的记录总数
 */
public record EncodingDetection(
        Charset fileCharset,
        BomMark bom,
        boolean mixedEncoding,
        Map<String, Integer> recordsPerCharset,
        Map<String, String> charsetRule,
        int totalRecords) {

    public EncodingDetection {
        recordsPerCharset = Collections.unmodifiableMap(new LinkedHashMap<>(recordsPerCharset));
        charsetRule = Collections.unmodifiableMap(new LinkedHashMap<>(charsetRule));
    }

    /** 指定字符集解码成功的记录数。 */
    public int recordsDecodedAs(Charset charset) {
        return recordsPerCharset.getOrDefault(charset.name(), 0);
    }

    /** 一行摘要，进界面与错误消息。 */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("编码探测：主编码 ").append(fileCharset == null ? "未判定" : fileCharset.name());
        sb.append("，").append(bom.present() ? "含" : "无").append(bom.label());
        sb.append("，共判定 ").append(totalRecords).append(" 条记录");
        if (mixedEncoding) {
            sb.append("；本表存在混编（");
            boolean first = true;
            for (Map.Entry<String, Integer> e : recordsPerCharset.entrySet()) {
                if (!first) {
                    sb.append("，");
                }
                first = false;
                sb.append(e.getKey()).append(' ').append(e.getValue()).append(" 条");
            }
            sb.append("）");
        }
        return sb.toString();
    }
}
