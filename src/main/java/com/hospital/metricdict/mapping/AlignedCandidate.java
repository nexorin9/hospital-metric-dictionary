package com.hospital.metricdict.mapping;

/**
 * 跨系统对齐后的候选 = 原有 {@link MatchCandidate} + <b>来源标记</b>。
 *
 * <p>与本轮之前的候选相比，只多两样东西：这条口径是从哪儿来的（{@link AlignmentSource}），
 * 以及对端码表 system / 映射集 id 是什么。没有这两样，复核的人看到候选无从判断可信度；
 * 有了这两样，「院内已发布映射」与「刚翻出来的等价关系」就能分别处置。
 *
 * <p>{@link #asCandidate()} 把来源标记摘掉，还原成统一候选，汇入既有候选集时用。
 */
public record AlignedCandidate(
        MatchCandidate candidate,
        AlignmentSource source,
        String sourceSystem,
        String conceptMapId) {

    public AlignedCandidate {
        if (candidate == null) {
            throw new com.hospital.metricdict.error.DictionaryException(
                    com.hospital.metricdict.error.DictionaryErrorCode.MISSING_FIELD,
                    "跨系统对齐候选缺少内层候选对象，不允许产出空候选");
        }
        if (source == null) {
            throw new com.hospital.metricdict.error.DictionaryException(
                    com.hospital.metricdict.error.DictionaryErrorCode.MISSING_FIELD,
                    "跨系统对齐候选缺少来源标记（concept_map / translate），来源不明不得进入人工确认队列");
        }
        conceptMapId = conceptMapId == null ? "" : conceptMapId;
    }

    /** 已发布 ConceptMap 只读匹配得到的候选。 */
    public static AlignedCandidate fromPublishedMap(MatchCandidate candidate, String sourceSystem,
                                                    String conceptMapId) {
        return new AlignedCandidate(candidate, AlignmentSource.CONCEPT_MAP, sourceSystem, conceptMapId);
    }

    /** {@code $translate} 现场翻译得到的候选。 */
    public static AlignedCandidate fromTranslate(MatchCandidate candidate, String targetSystem,
                                                String conceptMapId) {
        return new AlignedCandidate(candidate, AlignmentSource.TRANSLATE, targetSystem, conceptMapId);
    }

    public String caliberCode() {
        return candidate.caliberCode();
    }

    public double confidence() {
        return candidate.confidence();
    }

    public boolean fromTranslate() {
        return source == AlignmentSource.TRANSLATE;
    }

    /** 机器可读来源键（{@code source=translate}），供 JSON 与断言使用。 */
    public String sourceKey() {
        return source.key();
    }

    /** 摘掉来源标记，还原成统一候选并入既有候选集。 */
    public MatchCandidate asCandidate() {
        return candidate;
    }

    /** 同一口径经不同来源同时命中时取证据更强的一条；证据同强度时保留先到的那条。 */
    public AlignedCandidate betterThan(AlignedCandidate other) {
        if (other == null) {
            return this;
        }
        return other.candidate.betterThan(this.candidate) == other.candidate ? other : this;
    }
}