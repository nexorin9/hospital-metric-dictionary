package com.hospital.metricdict.eval;

/**
 * 单列在某一条路径上的评测结果。
 *
 * <p>刻意保留 {@code actualCaliberCode} 为空串而不是 null：口径挂不上的列很多，
 * 空串表示「这条路径什么都没给」，是评测里占比最大的一类结果，不该用 null 混过去。
 *
 * <p>{@code degraded} 只对模型路径有意义——降级列的 {@code mapped} 恒为 false，
 * 模型不可达时绝不把不确定的猜测当成映射结果算进命中率。
 */
public record ColumnOutcome(
        String triple,
        String viewName,
        String colName,
        String goldCaliberCode,
        String actualCaliberCode,
        String path,
        double confidence,
        boolean mapped,
        boolean correct,
        String missReason,
        boolean degraded,
        String degradedFrom,
        long elapsedMs) {

    /** 未挂上时的原因编码：确定性路径给 noHit/belowThreshold/ambiguous，模型路径给退化原因码。 */
    public static final String MISS_NO_HIT = "noHit";
    public static final String MISS_BELOW_THRESHOLD = "belowThreshold";
    public static final String MISS_AMBIGUOUS = "ambiguous";
    public static final String MISS_NO_CANDIDATE = "noCandidate";

    public ColumnOutcome {
        triple = triple == null ? "" : triple;
        viewName = viewName == null ? "" : viewName;
        colName = colName == null ? "" : colName;
        goldCaliberCode = goldCaliberCode == null ? "" : goldCaliberCode;
        actualCaliberCode = actualCaliberCode == null ? "" : actualCaliberCode;
        path = path == null ? "" : path;
        missReason = missReason == null ? "" : missReason;
        degradedFrom = degradedFrom == null ? "" : degradedFrom;
    }

    public boolean positive() {
        return !goldCaliberCode.isEmpty();
    }

    /** 面向报告的挂载结果文案。 */
    public String mappedLabel() {
        if (mapped) {
            return actualCaliberCode + "(" + path + ")";
        }
        return "未挂载";
    }
}