package com.hospital.metricdict.messy;

import java.util.Collections;
import java.util.List;

/**
 * 一份导出表解析完毕后的完整结论。
 *
 * <p>这份结论刻意<b>不是</b>「一列一个名字」的列表，而是连同脏数据痕迹一起交给上层：
 * 编码判定、跳过行、截断留痕、重名冲突四类信息与列清单并列呈现。
 * 因为导入页面上真正要说清楚的一句话是
 * 「这份表我读进来了 47 列、跳过了 12 行、有 3 列重名、2 列被截断」，
 * 只给列清单的话，科室只能自己去猜那些没出现的列去哪了。
 *
 * @param viewName        报表视图名
 * @param sourceName      逻辑来源名（错误消息与界面用，不含文件系统绝对路径）
 * @param columns         列清单（保持导出表物理顺序，含重名列）
 * @param samples         每列样例值，下标与 {@code colOrdinal - 1} 对齐
 * @param skips           被跳过的行
 * @param truncations     截断留痕
 * @param conflicts       重名列冲突标注
 * @param encoding        编码探测结论
 */
public record ParsedExportTable(
        String viewName,
        String sourceName,
        List<ParsedColumn> columns,
        List<List<String>> samples,
        List<RowSkip> skips,
        List<TruncationRecord> truncations,
        List<DuplicateConflict> conflicts,
        EncodingDetection encoding) {

    public ParsedExportTable {
        columns = List.copyOf(columns);
        samples = List.copyOf(samples);
        skips = List.copyOf(skips);
        truncations = List.copyOf(truncations);
        conflicts = List.copyOf(conflicts);
    }

    /** 被跳过的行数（上层导入结果里以 {@code skippedRows} 暴露）。 */
    public int skippedRows() {
        return skips.size();
    }

    /** 实际参与口径对照的列数（含重名列，不做去重）。 */
    public int columnCount() {
        return columns.size();
    }

    /** 某一列的样例值；越界返回空列表。 */
    public List<String> samplesOf(int colOrdinal) {
        int idx = colOrdinal - 1;
        if (idx < 0 || idx >= samples.size()) {
            return Collections.emptyList();
        }
        return samples.get(idx);
    }

    /** 导入结果摘要，一行说清「读进来多少、丢了多少、留了多少痕」。 */
    public String summary() {
        return "视图 " + viewName + "：解析出 " + columnCount() + " 列，跳过 " + skippedRows()
                + " 行，截断 " + truncations.size() + " 列，重名冲突 " + conflicts.size()
                + " 处；" + encoding.summary();
    }
}