package com.hospital.metricdict.eval;

import java.time.Instant;
import java.util.List;

/**
 * 一次对照评测的完整结果。
 *
 * <p>不变量（每条都能在 {@code PathComparisonEvalTest} 里断言）：
 * <ol>
 *   <li>{@code rows().size() == columnCount == 样例集列数}——没有列被静默丢掉；</li>
 *   <li>逐列对照里的两列结果都来自<b>同一列输入</b>；</li>
 *   <li>评测<b>不产生任何业务状态</b>：本类里没有任何写回字段，
 *       降级列也只出现在报告里，不会推进到「待确认 → 已发布」。</li>
 * </ol>
 *
 * <p>{@code runAt} 与 {@code sampleSetLabel} 一起构成可复现凭据：同样规模的样例集
 * 在同一时点跑出来的数字，别人照着能重跑一遍对得上。
 */
public record EvalReport(
        String sampleSetLabel,
        Instant runAt,
        double threshold,
        int columnCount,
        List<EvalRow> rows,
        PathMetrics deterministicMetrics,
        PathMetrics modelMetrics,
        String conclusion) {

    public EvalReport {
        sampleSetLabel = sampleSetLabel == null ? "" : sampleSetLabel;
        runAt = runAt == null ? Instant.now() : runAt;
        rows = rows == null ? List.of() : List.copyOf(rows);
        conclusion = conclusion == null ? "" : conclusion;
    }

    /** 逐列对照明细的行数，须等于样例集列数。 */
    public int entryCount() {
        return rows.size();
    }

    /** 两条路径结论不一致的列数。 */
    public long divergentCount() {
        return rows.stream().filter(EvalRow::divergent).count();
    }

    /** 模型路径触发降级的列数。模型不可达时应等于模型路径实际发起过外发的列数。 */
    public long degradedCount() {
        return rows.stream().filter(r -> r.model() != null && r.model().degraded()).count();
    }

    /** 两条路径都在的逐列结果；任一路径缺失时返回空列表而不是静默少算。 */
    public List<ColumnOutcome> allOutcomes(boolean modelPath) {
        return rows.stream()
                .map(r -> modelPath ? r.model() : r.deterministic())
                .filter(java.util.Objects::nonNull)
                .toList();
    }
}