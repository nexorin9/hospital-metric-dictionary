package com.hospital.metricdict.graph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 口径依赖图。有向图，方向为「上游口径 → 下游口径」：
 * A 登记了 {@code declared_downstream=[B]}，即 A→B，语义是
 * <b>要重算 A，得先有 B</b>。
 *
 * <p>节点取院内字典里未归档的口径编码（caliber_code），边带来源分类。
 * 节点顺序固定为 caliber_code 升序——环检出结果与边插入顺序无关，
 * 界面上同一条环两次打开给出同一份清单，便于逐条核对。
 */
public final class DependencyGraph {

    private final List<String> nodes;
    private final Map<String, List<DependencyEdge>> outEdges;
    private final List<DependencyEdge> allEdges;

    private DependencyGraph(List<String> nodes, Map<String, List<DependencyEdge>> outEdges, List<DependencyEdge> allEdges) {
        this.nodes = List.copyOf(nodes);
        this.outEdges = Collections.unmodifiableMap(outEdges);
        this.allEdges = List.copyOf(allEdges);
    }

    public static Builder builder() {
        return new Builder();
    }

    public List<String> nodes() {
        return nodes;
    }

    public List<DependencyEdge> edges() {
        return allEdges;
    }

    public List<DependencyEdge> outEdgesOf(String caliberCode) {
        return outEdges.getOrDefault(caliberCode, List.of());
    }

    /** 按分类取边，界面上的「依赖来源分布」直接用它。 */
    public List<DependencyEdge> edgesOfType(DependencyEdgeType type) {
        List<DependencyEdge> out = new ArrayList<>();
        for (DependencyEdge e : allEdges) {
            if (e.type() == type) {
                out.add(e);
            }
        }
        return out;
    }

    public boolean isEmpty() {
        return nodes.isEmpty() && allEdges.isEmpty();
    }

    public int edgeCount() {
        return allEdges.size();
    }

    public static final class Builder {
        private final Map<String, List<DependencyEdge>> outEdges = new LinkedHashMap<>();
        private final List<DependencyEdge> allEdges = new ArrayList<>();

        /** 注册一个节点（口径编码）。重复注册不改变顺序。 */
        public Builder node(String caliberCode) {
            outEdges.computeIfAbsent(caliberCode, k -> new ArrayList<>());
            return this;
        }

        public Builder nodes(Iterable<String> caliberCodes) {
            for (String c : caliberCodes) {
                node(c);
            }
            return this;
        }

        /**
         * 加一条边。两端点会自动补注册为节点——这样指向未登记口径的
         * 「悬空依赖」也能进图、也能被标 unknown，而不是在构建期被悄悄丢掉。
         */
        public Builder edge(DependencyEdge e) {
            if (e == null) {
                return this;
            }
            node(e.from());
            node(e.to());
            List<DependencyEdge> bucket = outEdges.get(e.from());
            for (DependencyEdge existing : bucket) {
                if (existing.sameEndpoints(e)) {
                    // 同一对端点已有边：不静默覆盖，先登记的来源分类算数
                    return this;
                }
            }
            bucket.add(e);
            allEdges.add(e);
            return this;
        }

        public Builder edges(Iterable<DependencyEdge> es) {
            for (DependencyEdge e : es) {
                edge(e);
            }
            return this;
        }

        public DependencyGraph build() {
            List<String> ordered = new ArrayList<>(outEdges.keySet());
            Collections.sort(ordered);
            Map<String, List<DependencyEdge>> frozen = new LinkedHashMap<>();
            for (String n : ordered) {
                frozen.put(n, Collections.unmodifiableList(new ArrayList<>(outEdges.get(n))));
            }
            return new DependencyGraph(ordered, frozen, new ArrayList<>(allEdges));
        }
    }

    /**
     * 环检出的结果。列出图里的全部<b>环</b>——即自指或互指的强连通分量；
     * 孤立单点不算环，单独成条不算环。
     *
     * @param cycles            每个环内节点集合，内部升序、环之间按首节点升序
     * @param componentCount    精确强连通分量总数（含非环单点），便于核对「N 条口径、无环」
     */
    public record Cycles(List<List<String>> cycles, int componentCount) {

        public Cycles {
            cycles = cycles.stream().map(List::copyOf).toList();
        }

        public boolean isEmpty() {
            return cycles.isEmpty();
        }

        public boolean hasCycleFor(String caliberCode) {
            return cycleOf(caliberCode) != null;
        }

        /** 返回该口径所在环的完整清单；不在任何环里返回 {@code null}。 */
        public List<String> cycleOf(String caliberCode) {
            for (List<String> c : cycles) {
                if (c.contains(caliberCode)) {
                    return c;
                }
            }
            return null;
        }
    }

    /**
     * 在本图上跑强连通分量，得出全部环。
     *
     * <p>用 {@code batchSize=1}：参考实现的分批语义会把<b>连续的孤立单点
     * 合并进同一条输出</b>，环判定不能沿用那个合并视图，否则「{某环} + 后面三个
     * 无关单点」会被报成一条四节点环。这里要的是精确划分，故每个分量单独成条；
     * 分批语义本身由对照用例单独守着。
     *
     * @param cycleCheckSelfLoop 自指环（A→A）是否算环。默认算
     */
    public Cycles detectCycles() {
        return detectCycles(true);
    }

    public Cycles detectCycles(boolean cycleCheckSelfLoop) {
        List<String> ordered = nodes();
        Map<String, Long> idOf = new LinkedHashMap<>();
        Map<Long, String> codeOf = new LinkedHashMap<>();
        long next = 1L;
        for (String code : ordered) {
            idOf.put(code, next);
            codeOf.put(next, code);
            next++;
        }
        List<Long> ids = new ArrayList<>(idOf.values());

        Set<String> selfLoops = new LinkedHashSet<>();
        for (DependencyEdge e : allEdges) {
            if (e.from().equals(e.to())) {
                selfLoops.add(e.from());
            }
        }

        List<Set<Long>> raw = LongTarjan.componentsOf(ids, id -> {
            List<Long> followers = new ArrayList<>();
            for (DependencyEdge e : outEdgesOf(codeOf.get(id))) {
                Long fid = idOf.get(e.to());
                if (fid != null) {
                    followers.add(fid);
                }
            }
            return followers;
        });

        List<List<String>> cycles = new ArrayList<>();
        for (Set<Long> component : raw) {
            List<String> members = new ArrayList<>();
            for (Long id : component) {
                members.add(codeOf.get(id));
            }
            Collections.sort(members);
            boolean isCycle = members.size() > 1 || (cycleCheckSelfLoop && selfLoops.contains(members.get(0)));
            if (isCycle) {
                cycles.add(members);
            }
        }
        cycles.sort((a, b) -> a.get(0).compareTo(b.get(0)));
        return new Cycles(cycles, raw.size());
    }
}