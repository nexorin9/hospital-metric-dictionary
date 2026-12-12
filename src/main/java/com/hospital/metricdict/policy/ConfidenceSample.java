package com.hospital.metricdict.policy;

import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;

/**
 * 置信度分布的一个取样点：一列在某条路径上的最高候选分。
 *
 * <p>没有候选的列（四条路径全未命中）以 {@link #UNMATCHED_PATH} + 0 分入样，
 * 不从分布里悄悄消失——「挂不上的那一堆」恰恰是信息科最想先看的一段。
 */
public record ConfidenceSample(String columnTriple, MatchPath path, double confidence) {

    /** 无命中列的占位路径，避免与真实路径混在一起被统计成「模式路径低分」。 */
    public static final MatchPath UNMATCHED_PATH = null;

    public ConfidenceSample {
        columnTriple = columnTriple == null ? "" : columnTriple;
        if (path != null && (confidence < 0.0 || confidence > 1.0)) {
            confidence = Math.max(0.0, Math.min(1.0, confidence));
        }
    }

    public static ConfidenceSample of(MatchCandidate best) {
        return of("", best);
    }

    public static ConfidenceSample of(String columnTriple, MatchCandidate best) {
        if (best == null) {
            return new ConfidenceSample(columnTriple, UNMATCHED_PATH, 0.0);
        }
        return new ConfidenceSample(columnTriple, best.path(), best.confidence());
    }

    public static ConfidenceSample unmatched(String columnTriple) {
        return new ConfidenceSample(columnTriple, UNMATCHED_PATH, 0.0);
    }

    public boolean matched() {
        return path != null;
    }
}
