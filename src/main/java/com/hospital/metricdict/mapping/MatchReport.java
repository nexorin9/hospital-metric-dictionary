package com.hospital.metricdict.mapping;

import java.util.List;

/**
 * 一个视图的挂载结果：挂上的列 + 挂不上的列。
 *
 * <p>不变量（每条都能在 {@code DeterministicMatcherTest} 里断言）：
 * <ol>
 *   <li>{@code matched.size() + unmapped.size() == totalColumns()}，没有列被静默丢掉；</li>
 *   <li>两个清单的列三元组互不相交；</li>
 *   <li>{@code matched} 里每一列的置信度都 ≥ 阈值；</li>
 *   <li>{@code unmapped} 里没有任何一列产出过可落库的绑定。</li>
 * </ol>
 */
public record MatchReport(
        String viewName,
        List<ColumnMatchResult> matched,
        List<UnmappedColumn> unmapped,
        int totalColumns,
        double threshold) {

    public MatchReport {
        matched = matched == null ? List.of() : List.copyOf(matched);
        unmapped = unmapped == null ? List.of() : List.copyOf(unmapped);
    }

    /** 挂不上的列里，最高置信度的那一条。用于界面顶部提示「本批最接近但不够格的是哪列」。 */
    public UnmappedColumn closestButRejected() {
        UnmappedColumn best = null;
        for (UnmappedColumn u : unmapped) {
            if (best == null || u.nearestConfidence() > best.nearestConfidence()) {
                best = u;
            }
        }
        return best;
    }
}
