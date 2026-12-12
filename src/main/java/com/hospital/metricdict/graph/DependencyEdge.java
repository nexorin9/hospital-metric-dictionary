package com.hospital.metricdict.graph;

/**
 * 一条口径依赖边。方向固定为「上游口径 → 下游口径」，
 * 与 {@code declared_downstream} 的语义一致：A 依赖 B，则记 A→B。
 *
 * @param from          上游口径编码
 * @param to            下游口径编码
 * @param type          边来源分类（declared / derived / unknown）
 * @param basisDigest   依据指纹：declared 记登记操作摘要，derived 记规则指纹，
 *                      unknown 记来源标识；为空串表示该边无依据可追
 */
public record DependencyEdge(String from, String to, DependencyEdgeType type, String basisDigest) {

    public static final String NO_BASIS = "";

    public DependencyEdge {
        if (from == null || from.isBlank()) {
            throw new IllegalArgumentException("依赖边上游口径编码不能为空");
        }
        if (to == null || to.isBlank()) {
            throw new IllegalArgumentException("依赖边下游口径编码不能为空");
        }
        if (type == null) {
            type = DependencyEdgeType.UNKNOWN;
        }
        if (basisDigest == null) {
            basisDigest = NO_BASIS;
        }
    }

    public static DependencyEdge declared(String from, String to) {
        return new DependencyEdge(from, to, DependencyEdgeType.DECLARED, NO_BASIS);
    }

    public static DependencyEdge derived(String from, String to, String ruleFingerprint) {
        return new DependencyEdge(from, to, DependencyEdgeType.DERIVED, ruleFingerprint == null ? NO_BASIS : ruleFingerprint);
    }

    public static DependencyEdge unknown(String from, String to, String sourceNote) {
        return new DependencyEdge(from, to, DependencyEdgeType.UNKNOWN, sourceNote == null ? NO_BASIS : sourceNote);
    }

    /** 同一对端点只保留一条边；来源分类不同时以先登记的为准，不做静默覆盖。 */
    public boolean sameEndpoints(DependencyEdge other) {
        return other != null && from.equals(other.from) && to.equals(other.to);
    }
}