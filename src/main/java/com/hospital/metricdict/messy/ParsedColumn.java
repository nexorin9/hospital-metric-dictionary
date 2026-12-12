package com.hospital.metricdict.messy;

/**
 * 一列解析结果。
 *
 * @param colOrdinal     列序号（1 起，与导出表物理顺序一致）
 * @param rawName        表头原始文本（未归一化，truncated 为 true 时已是截断后的值）
 * @param normalizedKey  归一化列名键，供同名检测与口径匹配使用
 * @param displayName    归一化后的可读列名
 * @param duplicateOf    若与先前列同名，指向首现列序号；否则为 0
 * @param truncated      列名是否被截断（详情见 {@link TruncationRecord}）
 */
public record ParsedColumn(
        int colOrdinal,
        String rawName,
        String normalizedKey,
        String displayName,
        int duplicateOf,
        boolean truncated) {

    public boolean duplicate() {
        return duplicateOf > 0;
    }

    /** 该列的冲突标注，无冲突返回 {@code null}。 */
    public DuplicateConflict conflictOrNull() {
        if (!duplicate()) {
            return null;
        }
        return new DuplicateConflict(colOrdinal, normalizedKey, duplicateOf, displayName);
    }
}