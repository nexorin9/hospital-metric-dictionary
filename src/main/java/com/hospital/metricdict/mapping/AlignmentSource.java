package com.hospital.metricdict.mapping;

/**
 * 跨系统口径候选的<b>来源标记</b>。
 *
 * <p>同一个口径编码可能从两条完全不同的来路进候选集：
 * 院内已发布的 ConceptMap 制品里查到的（{@link #CONCEPT_MAP}），
 * 或者对院内 FHIR 术语服务发起 {@code $translate} 现场翻出来的（{@link #TRANSLATE}）。
 *
 * <p>来源标记必须一路带到候选上，不能在并集时抹平：复核的人看到 {@code FY1-0140} 这条口径，
 * 需要知道它是「三周前那次人工确认过的对照关系」，还是「今天早上刚翻出来的一个等价关系」——
 * 后者当场就能作废，前者作废要走变更。来源不同，处置路径就不同。
 */
public enum AlignmentSource {

    /** 院内已发布 ConceptMap 制品的只读匹配结果（草稿 / 待确认不参与）。 */
    CONCEPT_MAP("concept_map"),

    /** 院内 FHIR R4 术语服务 {@code $translate} 的现场翻译结果。 */
    TRANSLATE("translate");

    private final String key;

    AlignmentSource(String key) {
        this.key = key;
    }

    /** 机器可读键，落 JSON 与断言用（{@code source=translate}）。 */
    public String key() {
        return key;
    }
}
