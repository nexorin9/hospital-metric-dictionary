package com.hospital.metricdict.rule;

import com.hospital.metricdict.graph.DependencyEdge;
import com.hospital.metricdict.graph.DependencyEdgeType;
import com.hospital.metricdict.graph.DerivedDependencySource;

import java.util.List;

/**
 * 一条规则跑完交出的派生依赖边集合，直接充当依赖图的派生边来源口。
 *
 * <p>两条硬约束在这里落定，不留给调用方记：
 * <ul>
 *   <li>每条边必须是 {@link DependencyEdgeType#DERIVED}，不是 declared——登记声明与规则产出
 *       是两回事，混在一起就看不出这条依赖是谁连出来的；</li>
 *   <li>每条边的依据必须是本规则的源码指纹。指纹为空说明「这条边不知道出自哪一版规则」，
 *       此时宁可整批不产出，也不放一条无依据的边进图。</li>
 * </ul>
 */
public record DerivedEdgeSet(String ruleName,
                             String ruleFingerprint,
                             List<DependencyEdge> edges) implements DerivedDependencySource {

    public DerivedEdgeSet {
        if (ruleName == null || ruleName.isBlank()) {
            throw new IllegalArgumentException("派生边集合必须记下规则文件名，否则来源追不回");
        }
        if (ruleFingerprint == null || ruleFingerprint.isBlank()) {
            throw new IllegalArgumentException("派生边集合必须记下规则源码指纹（规则 '" + ruleName + "'）");
        }
        edges = List.copyOf(edges);
    }

    public static DerivedEdgeSet empty(String ruleName, String ruleFingerprint) {
        return new DerivedEdgeSet(ruleName, ruleFingerprint, List.of());
    }

    @Override
    public List<DependencyEdge> derivedEdges() {
        return edges;
    }

    public int size() {
        return edges.size();
    }

    public boolean isEmpty() {
        return edges.isEmpty();
    }

    /** 按下游口径编码取边，界面上的「这条口径靠哪条规则连出下游」直接用它。 */
    public List<DependencyEdge> edgesFrom(String upstreamCode) {
        return edges.stream().filter(e -> e.from().equals(upstreamCode)).toList();
    }
}
