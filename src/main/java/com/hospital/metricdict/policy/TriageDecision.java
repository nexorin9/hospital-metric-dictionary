package com.hospital.metricdict.policy;

import com.hospital.metricdict.mapping.MatchCandidate;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 分流判定结果。一列一份，界面上的 needs-review 列就是 {@code requiresHumanConfirm} 为真的那些。
 *
 * <p>{@code vetoReasons} 保留<b>全部</b>命中的一票否决项，而不是只留第一条：
 * 复核的人常同时撞上「置信度不够 + 落在环里」，只报一条会让人以为把阈值调低就能放行，
 * 实际上环还在那儿等着。全部列出来，才知道该去消环而不是去调阈值。
 */
public record TriageDecision(
        String columnTriple,
        MatchCandidate best,
        MatchCandidate bestByPath,
        double pathThreshold,
        TriageReason primaryReason,
        List<TriageReason> vetoReasons,
        Set<String> hitPublishedCalibers,
        boolean requiresHumanConfirm,
        String detail,
        Instant evaluatedAt) {

    public TriageDecision {
        columnTriple = columnTriple == null ? "" : columnTriple;
        vetoReasons = vetoReasons == null ? List.of() : List.copyOf(vetoReasons);
        hitPublishedCalibers = hitPublishedCalibers == null ? Set.of() : Set.copyOf(hitPublishedCalibers);
        primaryReason = primaryReason == null ? TriageReason.CLEAR : primaryReason;
        detail = detail == null ? "" : detail;
        evaluatedAt = evaluatedAt == null ? Instant.now() : evaluatedAt;
    }

    public double confidence() {
        return best == null ? 0.0 : best.confidence();
    }

    /** 分流判定待复核清单（needs-review）。 */
    public static List<TriageDecision> needsReview(List<TriageDecision> all) {
        if (all == null) {
            return List.of();
        }
        return all.stream().filter(TriageDecision::requiresHumanConfirm).toList();
    }

    /** 分流判定可自动放行清单。 */
    public static List<TriageDecision> autoPass(List<TriageDecision> all) {
        if (all == null) {
            return List.of();
        }
        return all.stream().filter(d -> !d.requiresHumanConfirm()).toList();
    }
}