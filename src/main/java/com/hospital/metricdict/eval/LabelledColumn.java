package com.hospital.metricdict.eval;

import com.hospital.metricdict.mapping.ExportColumn;

/**
 * 评测样例里的一列：导出列形态 + 人工标注的正确答案。
 *
 * <p>{@code goldCaliberCode} 为空串表示<b>负例</b>——这一列本来就不该挂到任何口径上
 * （ETL 批次号、跑批时间、哈希校验位这类技术字段）。负例存在的意义是压住
 * 「看着最像就硬挂上去」的冲动：只统计正例的评测看不见误挂，
 * 而误挂恰恰是统计口径字典里最难回溯的那一类错。
 *
 * <p>{@code variant} 记录这一列是怎么造出来的（精确同名 / 别名 / 带前缀 / 带后缀），
 * 只服务于报告里的分档统计，不参与判定。
 */
public record LabelledColumn(ExportColumn column, String goldCaliberCode, String variant) {

    public LabelledColumn {
        if (column == null) {
            throw new IllegalArgumentException("标注样例缺少列定义，无法参与评测");
        }
        goldCaliberCode = goldCaliberCode == null ? "" : goldCaliberCode.trim();
        variant = variant == null ? "" : variant.trim();
    }

    /** 是否为「应当挂不上」的负例。 */
    public boolean expectsUnmapped() {
        return goldCaliberCode.isEmpty();
    }

    /** 判定某条路径给出的实际口径是否与标注一致。负例只有在「什么都没挂」时才算对。 */
    public boolean correct(String actualCaliberCode) {
        String actual = actualCaliberCode == null ? "" : actualCaliberCode;
        return goldCaliberCode.equals(actual);
    }

    public String triple() {
        return column.triple();
    }
}