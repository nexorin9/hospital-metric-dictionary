package com.hospital.metricdict.policy;

import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.mapping.UnmappedColumn;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 置信度分布视图：按<b>路径</b>分箱，而不是把所有列摊成一根直方图。
 *
 * <p>为什么不合并成一根：精确路径的分天然挤在 0.95，模式路径的分天然散在 0.40–0.90，
 * 混在一起看谁都说不出「0.62 的那 30 列是哪儿来的」。按路径切开之后，
 * 每条路径自己的分数带一眼可见，阈值该定在哪一档才有依据。
 *
 * <p>无命中的列单独计入 {@code unmatchedTriples}，不进分箱——它们没有路径，
 * 混进任何一条路径的箱里都是在替系统编造「它是被这条路认出来的」。
 */
public final class ConfidenceDistribution {

    /** 分箱边界：与 {@link PathThresholdPolicy} 的四档阈值对齐，箱沿落在档位上。 */
    public static final double[] BIN_EDGES = {0.0, 0.40, 0.55, 0.70, 0.85, 1.0};

    /** 每箱最多记住几个列标识，供界面点开看样本；超出部分只计数。 */
    private static final int MAX_SAMPLES_PER_BIN = 5;

    private final String viewName;
    private final List<ConfidenceBin> bins;
    private final List<String> unmatchedTriples;
    private final Map<MatchPath, Integer> totalByPath;

    private ConfidenceDistribution(String viewName, List<ConfidenceBin> bins,
                                   List<String> unmatchedTriples, Map<MatchPath, Integer> totalByPath) {
        this.viewName = viewName == null ? "" : viewName;
        this.bins = List.copyOf(bins);
        this.unmatchedTriples = List.copyOf(unmatchedTriples);
        this.totalByPath = Map.copyOf(totalByPath);
    }

    public static ConfidenceDistribution of(String viewName, List<ConfidenceSample> samples) {
        List<ConfidenceBin> bins = new ArrayList<>();
        List<String> unmatched = new ArrayList<>();
        Map<MatchPath, Integer> byPath = new EnumMap<>(MatchPath.class);

        if (samples != null) {
            for (ConfidenceSample s : samples) {
                if (s == null) {
                    continue;
                }
                if (!s.matched()) {
                    unmatched.add(s.columnTriple());
                    continue;
                }
                byPath.merge(s.path(), 1, Integer::sum);
                bins.add(box(s));
            }
        }

        // 逐列成箱后必须再合一次：同一路径、同一区间的列是同一箱，
        // 否则面板上 0.58 与 0.50 会排成两个各 1 列的箱子，看着像「这一档只挂上一列」，
        // 阈值定在哪一档也就失去了依据。
        Map<String, ConfidenceBin> mergedByKey = new LinkedHashMap<>();
        for (ConfidenceBin b : bins) {
            String key = b.path().name() + '@' + b.lower() + '-' + b.upper();
            ConfidenceBin prev = mergedByKey.get(key);
            if (prev == null) {
                mergedByKey.put(key, b);
                continue;
            }
            List<String> triples = new ArrayList<>(prev.sampleTriples());
            for (String t : b.sampleTriples()) {
                if (triples.size() < MAX_SAMPLES_PER_BIN) {
                    triples.add(t);
                }
            }
            mergedByKey.put(key, new ConfidenceBin(b.path(), b.lower(), b.upper(),
                    prev.count() + b.count(), triples));
        }

        List<ConfidenceBin> merged = new ArrayList<>(mergedByKey.values());
        merged.sort(Comparator.comparing((ConfidenceBin b) -> b.path().ordinal())
                .thenComparingDouble(ConfidenceBin::lower));

        return new ConfidenceDistribution(viewName, merged, unmatched, byPath);
    }

    private static ConfidenceBin box(ConfidenceSample s) {
        double lower = BIN_EDGES[0];
        double upper = BIN_EDGES[BIN_EDGES.length - 1];
        for (int i = 0; i < BIN_EDGES.length - 1; i++) {
            if (ConfidenceBin.inBin(s.confidence(), BIN_EDGES[i], BIN_EDGES[i + 1])) {
                lower = BIN_EDGES[i];
                upper = BIN_EDGES[i + 1];
                break;
            }
        }
        return new ConfidenceBin(s.path(), lower, upper, 1, List.of(s.columnTriple()));
    }

    /**
     * 直接从匹配报告建分布：命中的列按最佳候选入箱，
     * 未命中的列带最近候选分入「无命中」栏（保留其分数供人工参考，但不计路径）。
     */
    public static ConfidenceDistribution fromReport(MatchReport report) {
        List<ConfidenceSample> samples = new ArrayList<>();
        if (report != null) {
            for (var m : report.matched()) {
                samples.add(ConfidenceSample.of(m.column().triple(), m.best()));
            }
            for (UnmappedColumn u : report.unmapped()) {
                samples.add(ConfidenceSample.unmatched(u.column().triple()));
            }
        }
        return of(report == null ? "" : report.viewName(), samples);
    }

    public String viewName() {
        return viewName;
    }

    public List<ConfidenceBin> bins() {
        return bins;
    }

    public List<ConfidenceBin> binsOf(MatchPath path) {
        return bins.stream().filter(b -> b.path() == path).toList();
    }

    public List<String> unmatchedTriples() {
        return unmatchedTriples;
    }

    public int unmatchedCount() {
        return unmatchedTriples.size();
    }

    public Map<MatchPath, Integer> totalByPath() {
        return totalByPath;
    }

    public int total() {
        int n = unmatchedTriples.size();
        for (int c : totalByPath.values()) {
            n += c;
        }
        return n;
    }

    /**
     * 某路径下置信度 ≥ 阈值的列数。
     *
     * <p>按箱下沿判定，不逐列比：阈值恰好落在箱沿（0.40/0.55/0.70/0.85）时结果精确；
     * 落在箱内时是<b>上界</b>——整箱会被算作达标，实际比这更高的列要少。
     * 之所以按箱算，是因为分布本来只保留箱级计数，逐列重算得留住全部分数，
     * 而面板上真正要回答的是「这一档大概牵动多少列」，上界够用；
     * 需要精确数时用 {@link #straddling} 指出会被劈开的那一箱，由复核的人自己点开看。
     */
    public int countAtOrAbove(MatchPath path, double threshold) {
        return binsOf(path).stream().filter(b -> b.entirelyAtOrAbove(threshold)).mapToInt(ConfidenceBin::count).sum();
    }

    /**
     * 阈值劈开的箱里有多少列——即「阈值动一下，有多少列的分流结果会翻转」。
     * 复核的人最需要这个数：它说明调阈值不是免费的。
     */
    public int straddling(MatchPath path, double threshold) {
        return binsOf(path).stream().filter(b -> b.straddles(threshold)).mapToInt(ConfidenceBin::count).sum();
    }

    /**
     * 若把某路径阈值改成新值，将新增（或减少）多少 needs-review。
     * 返回正数表示新阈值更高、会有更多列进 needs-review。
     *
     * <p>方向不能写反：阈值抬得越高，放行线越靠右，原本够格的列越要人看一眼，
     * 所以要减的是「低于新线」的部分，而不是「高于新线」的部分。
     *
     * <p>沿用 {@link #countAtOrAbove} 的箱沿口径，阈值落在箱内时本值同样是上界。
     */
    public int needsReviewDelta(MatchPath path, double from, double to) {
        return countAtOrAbove(path, from) - countAtOrAbove(path, to);
    }

    /** 文本直方图，直接贴进运行日志或面板的 {@code <pre>}。 */
    public String textHistogram() {
        StringBuilder sb = new StringBuilder();
        sb.append("视图 ").append(viewName).append(" 置信度分布：共 ").append(total())
                .append(" 列（无命中 ").append(unmatchedCount()).append(" 列）\n");
        for (ConfidenceBin b : bins) {
            sb.append(String.format("  %-8s %-16s %3d 列  %s%n",
                    b.path().zh(), b.label(), b.count(), bar(b.count())));
        }
        if (!unmatchedTriples.isEmpty()) {
            sb.append(String.format("  %-8s %-16s %3d 列  %s%n",
                    "无命中", "-", unmatchedCount(), bar(unmatchedCount())));
        }
        return sb.toString();
    }

    private static String bar(int count) {
        if (count <= 0) {
            return "";
        }
        int n = Math.min(40, count);
        return "#".repeat(n);
    }

    /** 便捷工厂：按路径 + 分数直接入样（测试与降级基线用）。 */
    public static ConfidenceDistribution ofSamples(String viewName, MatchCandidate... candidates) {
        List<ConfidenceSample> samples = new ArrayList<>();
        if (candidates != null) {
            for (MatchCandidate c : candidates) {
                samples.add(ConfidenceSample.of(c));
            }
        }
        return of(viewName, samples);
    }

    /** 供界面按路径分组渲染的只读集合。 */
    public Set<MatchPath> pathsPresent() {
        return new LinkedHashSet<>(totalByPath.keySet());
    }
}
