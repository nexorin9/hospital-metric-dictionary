package com.hospital.metricdict.policy;

import com.hospital.metricdict.mapping.MatchPath;

import java.time.Instant;

/**
 * 一条阈值变更审计。{@code decidedAt} 是决定时间，{@code effectiveAt} 是生效时间——
 * 两者分开记，是因为「今天开会定下来、下周一零点起按新阈值跑」是真实存在的运维动作，
 * 只记一个时间就说不清某条列当时是按哪一档判的。
 */
public record ThresholdPolicyEntry(
        long id,
        int policyVersion,
        MatchPath path,
        double oldThreshold,
        double newThreshold,
        String operator,
        Instant decidedAt,
        Instant effectiveAt,
        String basisKind,
        String basisDigest,
        String note) {

    public ThresholdPolicyEntry {
        path = path == null ? MatchPath.EXACT : path;
        operator = (operator == null || operator.isBlank()) ? "unknown" : operator;
        note = note == null ? "" : note;
        decidedAt = decidedAt == null ? Instant.now() : decidedAt;
        effectiveAt = effectiveAt == null ? decidedAt : effectiveAt;
    }

    /** 是否为「已决定但尚未生效」的预约变更。 */
    public boolean scheduled(Instant now) {
        return effectiveAt.isAfter(now == null ? Instant.now() : now);
    }

    public boolean raised() {
        return newThreshold > oldThreshold;
    }

    public String oneLine() {
        return String.format("v%d %s 阈值 %.2f → %.2f（%s 生效，%s）",
                policyVersion, path.zh(), oldThreshold, newThreshold,
                effectiveAt, operator);
    }
}
