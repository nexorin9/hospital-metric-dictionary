package com.hospital.metricdict.mapping;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 单列跨系统口径对齐的结果。
 *
 * <p>{@link #verdict()} 决定这一列能不能产出绑定；{@link #candidates()} 是证据，
 * 带来源标记（{@link AlignmentSource}）供人工复核时区分「已发布映射」与「刚翻出来的翻译」。
 *
 * <p>{@link #best()} 在 {@link AlignmentVerdict#CONFLICT} 下<b>为 null</b>：
 * 同一列命中多条口径时系统不替人选，即便最高分领先很多也不自动择一。
 * 需要展示「最接近的是哪条」时用 {@link #topForDisplay()}，那只是给人看的参考值。
 */
public record ColumnAlignment(
        ExportColumn column,
        AlignmentVerdict verdict,
        List<AlignedCandidate> candidates,
        String reasonCode,
        String detail,
        MatchCandidate best,
        double threshold) {

    public ColumnAlignment {
        if (column == null) {
            throw new com.hospital.metricdict.error.DictionaryException(
                    com.hospital.metricdict.error.DictionaryErrorCode.MISSING_FIELD,
                    "跨系统对齐结果缺少报表明细列，不允许产出无归属的对齐条目");
        }
        if (verdict == null) {
            throw new com.hospital.metricdict.error.DictionaryException(
                    com.hospital.metricdict.error.DictionaryErrorCode.MISSING_FIELD,
                    "跨系统对齐结果缺少判定结论，未判定也必须显式标出，不得留空");
        }
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        reasonCode = reasonCode == null ? "" : reasonCode;
        detail = detail == null ? "" : detail;
    }

    /** 唯一口径且过阈值。 */
    public static ColumnAlignment matched(ExportColumn col, List<AlignedCandidate> cands, MatchCandidate best,
                                          double threshold) {
        return new ColumnAlignment(col, AlignmentVerdict.MATCHED, cands, "", "", best, threshold);
    }

    /** 同一列命中多条口径：转人工确认，{@code best} 留空，系统不自动择一。 */
    public static ColumnAlignment conflict(ExportColumn col, List<AlignedCandidate> cands, String detail) {
        return new ColumnAlignment(col, AlignmentVerdict.CONFLICT, cands, "", detail, null, 0.0);
    }

    /** 对端不可用 / 未配置 / {@code total=0}：本列未判定，不是无映射。 */
    public static ColumnAlignment undecided(ExportColumn col, List<AlignedCandidate> cands,
                                            String reasonCode, String detail, double threshold) {
        return new ColumnAlignment(col, AlignmentVerdict.UNDECIDED, cands, reasonCode, detail, null, threshold);
    }

    /** 命中但证据低于阈值。 */
    public static ColumnAlignment belowThreshold(ExportColumn col, List<AlignedCandidate> cands,
                                                MatchCandidate best, String detail, double threshold) {
        return new ColumnAlignment(col, AlignmentVerdict.BELOW_THRESHOLD, cands, "", detail, best, threshold);
    }

    /** 四条路径与翻译都确实没命中。 */
    public static ColumnAlignment noHit(ExportColumn col, List<AlignedCandidate> cands) {
        return new ColumnAlignment(col, AlignmentVerdict.NO_HIT, cands, "", "", null, 0.0);
    }

    /** 命中的<b>不同</b>口径编码数——冲突判定的依据是口径数，不是候选条数。 */
    public int distinctCaliberCount() {
        Set<String> codes = new LinkedHashSet<>();
        for (AlignedCandidate c : candidates) {
            codes.add(c.caliberCode());
        }
        return codes.size();
    }

    /** 展示用最高分候选；{@link #best()} 为空（冲突）时仍可给出参考值，但不得据此落绑定。 */
    public AlignedCandidate topForDisplay() {
        AlignedCandidate top = null;
        for (AlignedCandidate c : candidates) {
            top = top == null ? c : top.betterThan(c);
        }
        return top;
    }

    /** 该列的候选中来自 {@code $translate} 的条数（验收用）。 */
    public long translateCandidateCount() {
        return candidates.stream().filter(AlignedCandidate::fromTranslate).count();
    }

    public boolean bindable() {
        return verdict.bindable();
    }

    public boolean needsHuman() {
        return verdict.needsHuman();
    }

    /** 转成既有「挂不上的列」清单条目，保持与上游同一种呈现方式。 */
    public UnmappedColumn toUnmappedColumn() {
        return switch (verdict) {
            case MATCHED -> null;
            case CONFLICT -> {
                AlignedCandidate top = topForDisplay();
                yield UnmappedColumn.ambiguous(column,
                        top == null ? null : top.asCandidate(),
                        top == null ? 0.0 : secondBestConfidence());
            }
            case BELOW_THRESHOLD -> UnmappedColumn.belowThreshold(column, best, threshold);
            case UNDECIDED -> UnmappedColumn.undecided(column, reasonCode, detail);
            case NO_HIT -> UnmappedColumn.noHit(column);
        };
    }

    private double secondBestConfidence() {
        List<AlignedCandidate> sorted = new ArrayList<>(candidates);
        sorted.sort((a, b) -> Double.compare(b.confidence(), a.confidence()));
        return sorted.size() > 1 ? sorted.get(1).confidence() : 0.0;
    }

    public String triple() {
        return column.triple();
    }
}