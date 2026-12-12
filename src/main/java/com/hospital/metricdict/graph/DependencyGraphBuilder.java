package com.hospital.metricdict.graph;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.hospital.metricdict.caliber.Caliber;

/**
 * 口径依赖图构建器。把三类边并到同一张图上：
 *
 * <ol>
 *   <li><b>declared</b>：口径管理员登记时写在 {@code declared_downstream} 里的下游编码；</li>
 *   <li><b>derived</b>：派生规则跑出来的产出边，带规则指纹；</li>
 *   <li><b>unknown</b>：来源说不清的边。两种情况会降级到这一类——
 *       指向一个本字典里根本没登记的口径（悬空依赖），或两端根本不在图内的派生边。
 *       降级只改分类、不丢边：环判定照常把它算进去，
 *       否则「环里恰好有一条说不清来路的依赖」就会被漏放。</li>
 * </ol>
 */
public final class DependencyGraphBuilder {

    private final List<Caliber> calibers;
    private final DerivedDependencySource derivedSource;

    public DependencyGraphBuilder(List<Caliber> calibers, DerivedDependencySource derivedSource) {
        this.calibers = calibers == null ? List.of() : calibers;
        this.derivedSource = derivedSource == null ? DerivedDependencySource.none() : derivedSource;
    }

    public static DependencyGraphBuilder of(List<Caliber> calibers) {
        return new DependencyGraphBuilder(calibers, DerivedDependencySource.none());
    }

    public DependencyGraph build() {
        Set<String> known = new LinkedHashSet<>();
        for (Caliber c : calibers) {
            known.add(c.caliberCode());
        }

        DependencyGraph.Builder g = DependencyGraph.builder();
        for (Caliber c : calibers) {
            g.node(c.caliberCode());
            for (String downstream : c.declaredDownstream()) {
                if (downstream == null || downstream.isBlank()) {
                    continue;
                }
                String target = downstream.trim();
                g.edge(known.contains(target)
                        ? DependencyEdge.declared(c.caliberCode(), target)
                        : DependencyEdge.unknown(c.caliberCode(), target, "指向未登记口径 " + target));
            }
        }

        List<DependencyEdge> derived = derivedSource.derivedEdges();
        if (derived != null) {
            for (DependencyEdge e : derived) {
                if (e == null) {
                    continue;
                }
                boolean bothKnown = known.contains(e.from()) && known.contains(e.to());
                g.edge(bothKnown ? e : DependencyEdge.unknown(e.from(), e.to(),
                        bothKnown ? "" : "派生边端点未登记口径"));
            }
        }
        return g.build();
    }
}