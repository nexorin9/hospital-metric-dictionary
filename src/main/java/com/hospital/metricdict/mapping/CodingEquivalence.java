package com.hospital.metricdict.mapping;

import java.util.Locale;

/**
 * FHIR R4 {@code Coding.equivalence} 到院内口径对齐置信度的归一化。
 *
 * <p>FHIR 定义了 8 种等价关系，强度差别很大。对到口径上就是这个差别：
 *
 * <ul>
 *   <li>{@code equivalent} / {@code equal}（{@code =}）—— 可以认为就是同一条口径，
 *       给 0.95，与已发布 ConceptMap 命中同档，允许直接进待确认草稿；</li>
 *   <li>{@code wider} / {@code narrower} / {@code subsumes} —— 概念范围不对等，
 *       挂上去会让口径数虚增或虚减，给 0.85：过阈值但界面必须把等价关系原样带出来让人看；</li>
 *   <li>{@code relatedto} / {@code inexact} —— 只是相关，给 0.70，低于 0.95 但仍高于 0.55 阈值，
 *       会进待确认等人复核，<b>不会</b>自动落库；</li>
 *   <li>{@code unmatched} / 空 / 未知取值 —— 对端自己都没说清关系，
 *       给 0.40（低于 0.55 阈值），强制走人工。</li>
 * </ul>
 *
 * <p>刻意不给「unmatched 就当没翻译」的处理：那会把一条对端明明回了的关系抹掉，
 * 让人以为这条列根本没有对照关系。宁可低分进清单，也不能悄悄丢证据。
 */
public enum CodingEquivalence {

    EQUIVALENT("equivalent", 0.95),
    EQUAL("equal", 0.95),
    WIDER("wider", 0.85),
    NARROWER("narrower", 0.85),
    SUBSUMES("subsumes", 0.85),
    RELATEDTO("relatedto", 0.70),
    INEXACT("inexact", 0.70),
    UNKNOWN("unmatched", 0.40);

    /** 未知等价关系的兜底取值：低于 0.55 阈值，强制人工。 */
    public static final double UNKNOWN_CONFIDENCE = 0.40;

    private final String wire;
    private final double confidence;

    CodingEquivalence(String wire, double confidence) {
        this.wire = wire;
        this.confidence = confidence;
    }

    public String wire() {
        return wire;
    }

    public double confidence() {
        return confidence;
    }

    /** 归一化对端返回的 equivalence 串；空串与未知取值一律落 {@link #UNKNOWN}。 */
    public static CodingEquivalence of(String equivalence) {
        if (equivalence == null || equivalence.isBlank()) {
            return UNKNOWN;
        }
        String e = equivalence.trim().toLowerCase(Locale.ROOT);
        return switch (e) {
            case "equivalent", "=" -> EQUIVALENT;
            case "equal" -> EQUAL;
            case "wider" -> WIDER;
            case "narrower" -> NARROWER;
            case "subsumes" -> SUBSUMES;
            case "relatedto", "related-to" -> RELATEDTO;
            case "inexact" -> INEXACT;
            default -> UNKNOWN;
        };
    }

    /** 归一化成置信度。 */
    public static double confidenceOf(String equivalence) {
        return of(equivalence).confidence();
    }
}