package com.hospital.metricdict.mapping;

/**
 * 一个挂载候选：某列可能挂到某条口径上，按 {@link MatchPath} 命中，附置信度与可核对理由。
 *
 * <p>{@code reason} 是给人看的一句话，必须说清「凭什么」——复核的人不会去读打分代码，
 * 只会读这句话，然后决定同不同意。
 */
public record MatchCandidate(
        String caliberCode,
        String caliberName,
        MatchPath path,
        double confidence,
        String reason) {

    public MatchCandidate {
        if (caliberCode == null || caliberCode.isBlank()) {
            throw new com.hospital.metricdict.error.DictionaryException(
                    com.hospital.metricdict.error.DictionaryErrorCode.MISSING_FIELD,
                    "挂载候选缺少 caliber_code，不允许产出无归属候选");
        }
        if (confidence < 0 || confidence > 1) {
            throw new com.hospital.metricdict.error.DictionaryException(
                    com.hospital.metricdict.error.DictionaryErrorCode.INVALID_FIELD,
                    "口径 '%s' 的候选置信度 %s 越界，取值必须在 [0,1] 内",
                    caliberCode, confidence);
        }
        reason = reason == null ? "" : reason;
    }

    /** 置信度是否达到阈值。 */
    public boolean meets(double threshold) {
        return confidence >= threshold;
    }

    /** 同一口径上出现多条候选时取置信度最高的一条。 */
    public MatchCandidate betterThan(MatchCandidate other) {
        if (other == null) {
            return this;
        }
        return other.confidence > this.confidence ? other : this;
    }
}
