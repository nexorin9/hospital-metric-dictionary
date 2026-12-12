package com.hospital.metricdict.mapping;

/**
 * 「挂不上的列」清单条目。
 *
 * <p>{@code nearest} 保留最高分候选（可能为空串），只是为了让人看见「差在哪」，
 * 它<b>不是</b>挂载结果：本类不产出 ColumnBinding，也没有任何仓储会读它去落库。
 */
public record UnmappedColumn(
        ExportColumn column,
        UnmappedReason reason,
        String nearestCaliberCode,
        double nearestConfidence,
        String detail) {

    public UnmappedColumn {
        reason = reason == null ? UnmappedReason.NO_HIT : reason;
        nearestCaliberCode = nearestCaliberCode == null ? "" : nearestCaliberCode;
        detail = detail == null ? "" : detail;
    }

    public static UnmappedColumn noHit(ExportColumn column) {
        return new UnmappedColumn(column, UnmappedReason.NO_HIT, "", 0.0,
                "列 '" + column.triple() + "' 在精确/别名/模式/已发布映射四条路径上均无候选");
    }

    public static UnmappedColumn belowThreshold(ExportColumn column, MatchCandidate top, double threshold) {
        return new UnmappedColumn(column, UnmappedReason.BELOW_THRESHOLD,
                top == null ? "" : top.caliberCode(), top == null ? 0.0 : top.confidence(),
                "列 '" + column.triple() + "' 最高候选置信度 "
                        + String.format("%.2f", top == null ? 0.0 : top.confidence())
                        + " 低于阈值 " + String.format("%.2f", threshold) + "，不做最近邻兜底");
    }

    public static UnmappedColumn ambiguous(ExportColumn column, MatchCandidate top, double runnerUp) {
        return new UnmappedColumn(column, UnmappedReason.AMBIGUOUS,
                top == null ? "" : top.caliberCode(), top == null ? 0.0 : top.confidence(),
                "列 '" + column.triple() + "' 有并列最高分候选（"
                        + String.format("%.2f", top == null ? 0.0 : top.confidence())
                        + " vs " + String.format("%.2f", runnerUp) + "），需人工择一");
    }

    public static UnmappedColumn undecided(ExportColumn column, String reasonCode, String detail) {
        return new UnmappedColumn(column, UnmappedReason.UNDECIDED, "", 0.0,
                "列 '" + column.triple() + "' 未判定（" + reasonCode + "）：" + detail);
    }

    public String triple() {
        return column.triple();
    }
}
