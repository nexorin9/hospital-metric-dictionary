package com.hospital.metricdict.unmapped;

import java.util.List;

/**
 * 「挂不上的列」清单导出：独立成片，标题行与表头都不与口径对照表重名。
 *
 * <p>混排的后果不是难看，是会出事：导给信息科的那份文件里如果既有确认过的映射行、
 * 又有还没结论的清单行，对方表格软件一排序就分不出哪些能直接用。因此本片：
 * <ul>
 *   <li>首行写死本片标题 {@link #SECTION_TITLE}，与口径对照表标题不同；</li>
 *   <li>保留一列恒为空的 {@code target_code}，让「本行没有口径」在文件里肉眼可见；</li>
 *   <li>{@link #dataRowCount(UnmappedList)} 恒等于清单行数，供导出件与界面互相核对。</li>
 * </ul>
 *
 * <p>编码沿用院内台账惯例：UTF-8 BOM + {@code \n} 换行，Excel 直接双击不乱码。
 */
public final class UnmappedListExporter {

    /** Excel 直接双击不乱码所需 BOM。 */
    public static final String UTF8_BOM = "\uFEFF";

    /** 本片标题；刻意与口径对照表标题措辞区分。 */
    public static final String SECTION_TITLE = "# 清单类型：挂不上的列（未挂载列清单，不含任何口径判定结果）";

    /** 与口径对照表不同的表头；{@code target_code} 恒为空列。 */
    public static final String[] HEADERS = {
            "view_name", "col_ordinal", "col_name", "failure_code", "failure_reason",
            "attempted_paths", "unmapped_reason", "nearest_caliber_code", "nearest_confidence",
            "sample_shape", "detail", "target_code"};

    private UnmappedListExporter() {
    }

    /** 导出正文（含标题行、空行、表头行与数据行）。 */
    public static String export(UnmappedList list) {
        if (list == null) {
            throw new IllegalArgumentException("挂不上列清单不得为空");
        }
        StringBuilder sb = new StringBuilder();
        sb.append(SECTION_TITLE).append('\n');
        sb.append("# view_name=").append(escape(list.viewName()))
                .append("; threshold=").append(String.format("%.2f", list.threshold()))
                .append("; unmapped=").append(list.size())
                .append("; total_columns=").append(list.totalColumns())
                .append('\n');
        sb.append('\n');
        sb.append(String.join(",", HEADERS)).append('\n');
        for (UnmappedEntry e : list.entries()) {
            sb.append(String.join(",", row(e))).append('\n');
        }
        return sb.toString();
    }

    /** 带 BOM 的完整文件内容，供下载端点直接写出。 */
    public static String exportForDownload(UnmappedList list) {
        return UTF8_BOM + export(list);
    }

    private static List<String> row(UnmappedEntry e) {
        return List.of(
                escape(e.viewName()),
                String.valueOf(e.colOrdinal()),
                escape(e.colName()),
                e.failureCode().name(),
                escape(e.failureCode().zh()),
                escape(e.attemptedSummary()),
                e.reason().name(),
                escape(e.nearestCaliberCode()),
                String.format("%.2f", e.nearestConfidence()),
                escape(e.sampleShape()),
                escape(e.detail()),
                e.targetCode());
    }

    /** 导出件建议文件名：视图名 + 片名，下游按名就能分清是哪一片。 */
    public static String suggestFileName(UnmappedList list) {
        return list.viewName() + "-unmapped-columns.csv";
    }

    /** 数据行数，供导出件与清单互相核对（不含标题行与表头行）。 */
    public static int dataRowCount(UnmappedList list) {
        return list == null ? 0 : list.size();
    }

    /** RFC4180 风格转义：含逗号、引号或换行的字段整体加引号，内部引号翻倍。 */
    static String escape(String raw) {
        if (raw == null) {
            return "";
        }
        boolean needQuote = raw.indexOf(',') >= 0 || raw.indexOf('"') >= 0
                || raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0;
        if (!needQuote) {
            return raw;
        }
        return '"' + raw.replace("\"", "\"\"") + '"';
    }
}