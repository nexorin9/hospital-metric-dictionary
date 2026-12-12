package com.hospital.metricdict.mapping;

import java.util.List;

/**
 * 单列的匹配结果。挂在挂不上的列也有 {@code candidates}（可能为空）：
 * 复核的人要看见「系统认为它最像谁、为什么不够格」，而不是只看到一句「没匹配上」。
 */
public record ColumnMatchResult(
        ExportColumn column,
        List<MatchCandidate> candidates,
        MatchCandidate best) {

    public ColumnMatchResult {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    public boolean mapped() {
        return best != null;
    }

    public double confidence() {
        return best == null ? 0.0 : best.confidence();
    }

    public String triple() {
        return column.triple();
    }
}
