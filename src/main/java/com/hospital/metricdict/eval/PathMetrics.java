package com.hospital.metricdict.eval;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单条路径的评测指标汇总。
 *
 * <p>五组数，各回答一个不同的问题：
 * <ul>
 *   <li><b>命中率</b>（{@code hitRate}）——挂上的列里有多少挂对了，衡量「挂得上」；</li>
 *   <li><b>误挂构成</b>（{@code missReasons} / {@code falsePositiveOnNegatives}）——挂错和该挂没挂分别占多少，
 *       决定阈值往哪边调；</li>
 *   <li><b>时延 P50/P95</b>——单列判定耗时，决定一整批导出表能不能在窗口内跑完；</li>
 *   <li><b>置信度分布</b>——挂上的那些分落在哪些档，决定阈值定在哪一档收益最大；</li>
 *   <li><b>降级比例</b>——模型路径不可用时有多少列退回确定性，衡量模型接入的稳定程度。</li>
 * </ul>
 *
 * <p>分位数用<b>最近秩法</b>（nearest-rank）：P95 取排序后第 {@code ceil(0.95*n)} 个样本。
 * 样本量百级、且耗时分布右偏，最近秩比线性插值更贴近「最慢的那批列到底多慢」这个问题，
 * 也不会像插值那样造出一个实测不存在的耗时值。
 */
public record PathMetrics(
        String path,
        int total,
        int mappedCount,
        int correctCount,
        int wrongCaliberCount,
        int positiveTotal,
        int positiveCorrect,
        int negativeTotal,
        int falsePositiveOnNegatives,
        Map<String, Integer> missReasons,
        double hitRate,
        double positiveAccuracy,
        double negativeAccuracy,
        double latencyAvgMs,
        double latencyP50Ms,
        double latencyP95Ms,
        long latencyMaxMs,
        Map<String, Integer> confidenceHistogram,
        int degradedCount,
        double degradedRatio) {

    /** 置信度直方图分档（左闭右开，最后一档右闭）。 */
    public static final String[] CONFIDENCE_BINS = {
            "0.00-0.30", "0.30-0.50", "0.50-0.70", "0.70-0.85", "0.85-1.00"};

    private static final double[] BIN_EDGES = {0.30, 0.50, 0.70, 0.85, 1.0000001};

    public PathMetrics {
        missReasons = ordered(missReasons);
        confidenceHistogram = ordered(confidenceHistogram);
    }

    /** 保留插入顺序：未命中率构成与置信度分档都要按固定顺序呈现在报告里。 */
    private static Map<String, Integer> ordered(Map<String, Integer> src) {
        return src == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(src));
    }

    /** 从一批单列结果汇总出一条路径的指标。 */
    public static PathMetrics of(String path, List<ColumnOutcome> outcomes) {
        int total = outcomes == null ? 0 : outcomes.size();
        int mapped = 0, correct = 0, wrong = 0;
        int posTotal = 0, posCorrect = 0, negTotal = 0, negFalsePositive = 0, degraded = 0;
        Map<String, Integer> miss = new LinkedHashMap<>();
        Map<String, Integer> hist = new LinkedHashMap<>();
        for (String bin : CONFIDENCE_BINS) {
            hist.put(bin, 0);
        }
        List<Long> latencies = new ArrayList<>();

        for (ColumnOutcome o : outcomes == null ? List.<ColumnOutcome>of() : outcomes) {
            if (o.mapped()) {
                mapped++;
                if (o.correct()) {
                    correct++;
                } else {
                    wrong++;
                }
                bump(hist, binOf(o.confidence()));
            } else {
                bump(miss, o.missReason().isEmpty() ? ColumnOutcome.MISS_NO_HIT : o.missReason());
            }
            if (o.positive()) {
                posTotal++;
                if (o.correct()) {
                    posCorrect++;
                }
            } else {
                negTotal++;
                if (o.mapped()) {
                    negFalsePositive++;
                }
            }
            if (o.degraded()) {
                degraded++;
            }
            latencies.add(o.elapsedMs());
        }

        latencies.sort(Long::compareTo);
        double avg = latencies.stream().mapToLong(Long::longValue).average().orElse(0.0);
        long max = latencies.isEmpty() ? 0L : latencies.get(latencies.size() - 1);

        return new PathMetrics(path, total, mapped, correct, wrong, posTotal, posCorrect,
                negTotal, negFalsePositive, ordered(miss),
                ratio(correct, total),
                ratio(posCorrect, posTotal),
                ratio(negTotal - negFalsePositive, negTotal),
                round(avg), percentile(latencies, 50), percentile(latencies, 95), max,
                ordered(hist), degraded, ratio(degraded, total));
    }

    private static String binOf(double confidence) {
        for (int i = 0; i < BIN_EDGES.length; i++) {
            if (confidence < BIN_EDGES[i]) {
                return CONFIDENCE_BINS[i];
            }
        }
        return CONFIDENCE_BINS[CONFIDENCE_BINS.length - 1];
    }

    private static void bump(Map<String, Integer> m, String key) {
        m.merge(key, 1, Integer::sum);
    }

    /** 最近秩法分位数。样本为空返回 0。 */
    static double percentile(List<Long> sorted, int p) {
        if (sorted == null || sorted.isEmpty()) {
            return 0.0;
        }
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        int idx = Math.min(Math.max(rank, 1), sorted.size()) - 1;
        return sorted.get(idx);
    }

    private static double ratio(int num, int den) {
        return den <= 0 ? 0.0 : round((double) num / den);
    }

    static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}