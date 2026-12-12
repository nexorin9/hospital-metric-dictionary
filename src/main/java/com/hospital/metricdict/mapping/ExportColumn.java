package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.Instant;
import java.util.List;

/**
 * 报表导出列实体。权威主键是三元组 (view_name, col_ordinal, col_name)。
 *
 * <p>为什么必须是三元组而不是只认列名：院内同一个导出视图里经常出现同名列
 * （例如两个 {@code 费用金额} 分属不同费用类别），跨视图同名列更是遍地都是。
 * 只拿列名去比对字段映射，字典会把两张不相干的表认成同一列，
 * 之后的口径对照与影响面分析会一路错下去。所以列序号也进主键。
 *
 * <p>{@code sampleFingerprint} 是样例值归一化后的 SHA-1，作一致性校验位：
 * 同一列名在不同批次导出里样例形态已经变了（枚举值改成编码、
 * 数值带上了单位后缀、日期从 {@code 2024-01-31} 变成 {@code 20240131}），
 * 指纹就对不上，旧映射不得自动沿用，必须回到待确认由人重新确认。
 */
public record ExportColumn(
        String viewName,
        int colOrdinal,
        String colName,
        List<String> sampleValues,
        String sampleFingerprint,
        String batchNo,
        Instant registeredAt) {

    /** 单列样例条数上限：样例只是给人眼看形态，不是数据副本。 */
    public static final int MAX_SAMPLE_PER_COLUMN = 20;

    public ExportColumn {
        if (viewName == null || viewName.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "缺少必填字段 view_name（报表导出视图名），列实体绑定三元组不完整");
        }
        if (colName == null || colName.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "视图 '%s' 的列缺少列名 view_name/col_ordinal/col_name 三元组不完整", viewName);
        }
        if (colOrdinal < 1) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "视图 '%s' 列 '%s' 的 col_ordinal 非法：%d，列序号从 1 开始", viewName, colName, colOrdinal);
        }
        sampleValues = sampleValues == null ? List.of() : List.copyOf(sampleValues);
        if (sampleValues.size() > MAX_SAMPLE_PER_COLUMN) {
            throw new DictionaryException(DictionaryErrorCode.SAMPLE_LIMIT_EXCEEDED,
                    "视图 '%s' 列 '%s' 的样例值 %d 条，超出单列上限 %d 条；样例只用于人工核形态，不得整列入库",
                    viewName, colName, sampleValues.size(), MAX_SAMPLE_PER_COLUMN);
        }
        if (sampleFingerprint == null || sampleFingerprint.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "视图 '%s' 列 '%s' 缺少 sample_fingerprint，无法做样例形态一致性校验", viewName, colName);
        }
    }

    /** 三元组的人类可读形式，用于冲突与不一致提示。 */
    public String triple() {
        return viewName + "#" + colOrdinal + "#" + colName;
    }

    /** 当前样例指纹是否与已登记的一致。不一致即拒绝沿用旧映射。 */
    public boolean fingerprintMatches(String expected) {
        return expected != null && expected.equalsIgnoreCase(sampleFingerprint);
    }
}