package com.hospital.metricdict.messy;

/**
 * 重名列冲突标注。
 *
 * <p>厂商表里两列都叫「金额」是常事（一个自费、一个医保支付）。这里的取舍是
 * <b>两列都留</b>：后出现的一列挂上 {@code duplicateOf} 指回首现列序号，
 * 既不覆盖也不丢弃。覆盖会让先到那列的口径被后来的悄悄换掉，
 * 丢弃会让后面那列凭空消失——两种做法都会让这张表「看起来能对上」，
 * 而真正的口径差异被埋在看不见的地方。
 *
 * @param colOrdinal     本列序号（1 起）
 * @param normalizedKey  归一化后的列名键（{@code ColumnNameNormalizer.key}）
 * @param duplicateOf    首现同名列的序号
 * @param displayName    归一化后的可读列名
 */
public record DuplicateConflict(int colOrdinal, String normalizedKey, int duplicateOf, String displayName) {

    public String describe() {
        return "第 " + colOrdinal + " 列 '" + displayName + "' 与第 " + duplicateOf
                + " 列同名（归一键 " + normalizedKey + "），已保留两列并标注冲突，未覆盖先到者";
    }
}