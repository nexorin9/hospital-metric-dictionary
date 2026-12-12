package com.hospital.metricdict.eval;

import com.hospital.metricdict.mapping.DeidentificationGuard;
import com.hospital.metricdict.mapping.DeterministicMatcher;
import com.hospital.metricdict.mapping.MappingDraft;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.mapping.ModelFallbackMapper;
import com.hospital.metricdict.mapping.UnmappedReason;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 模型路径与确定性路径的对照评测运行器（核心模块④ 的对照深度）。
 *
 * <p>它做的事只有一件：<b>把同一份脱敏标注样例集喂给两条路径，然后如实记账</b>。
 * 刻意不做的三件事：
 * <ol>
 *   <li><b>不改任何业务状态。</b>评测跑完不写库、不推进状态机，
 *       它的产物只是一份给阈值策略当依据的报告。</li>
 *   <li><b>不复用模型路径的结果去修确定性路径。</b>评测的价值恰恰在于两条路径
 *       各自独立作答，否则「对照」就成了自说自话。</li>
 *   <li><b>不吞异常。</b>模型路径的降级由 {@link ModelFallbackMapper} 负责并打标；
 *       但脱敏守卫这类安全拒收仍会上抛——评测集里混进患者可识别明细时，
 *       必须停下来，而不是把它算成一列「未命中」。</li>
 * </ol>
 *
 * <p>模型不可达时本运行器照常产出报告：模型路径那一列会被标成降级，
 * 且降级列的挂载结果恒为「未挂载」——退化丢的是排序精度，不是可用性，
 * 更不该把降级当成挂上。
 */
public final class PathComparisonEval {

    private final DeterministicMatcher deterministic;
    private final ModelFallbackMapper modelPath;

    public PathComparisonEval(DeterministicMatcher deterministic, ModelFallbackMapper modelPath) {
        if (deterministic == null) {
            throw new IllegalArgumentException("对照评测必须有一侧是确定性路径：没有底座就没有对照");
        }
        if (modelPath == null) {
            throw new IllegalArgumentException("对照评测必须有一侧是模型路径：只跑确定性路径得出的是自评");
        }
        this.deterministic = deterministic;
        this.modelPath = modelPath;
    }

    /** 跑一次评测。{@code runAt} 由调用方传入，便于测试与报告复现。 */
    public EvalReport run(LabelledSampleSet set, Instant runAt) {
        if (set == null || set.size() == 0) {
            throw new IllegalArgumentException("对照评测需要非空标注样例集");
        }
        List<EvalRow> rows = new ArrayList<>(set.size());
        for (LabelledColumn labelled : set.columns()) {
            // 评测要把样例值发进模型请求体，所以脱敏守卫必须在跑之前先过一遍：
            // 守卫只挂在 JDBC 采集那一层，评测集若是从别处装配的，漏过就会把
            // 患者可识别明细直接送到模型端点。这里不上抛就等于给守卫开了后门。
            DeidentificationGuard.guardColumn(labelled.column().viewName(),
                    labelled.column().colName(), labelled.column().sampleValues());
            ColumnOutcome det = runDeterministic(labelled, set);
            ColumnOutcome mod = runModel(labelled, set);
            rows.add(new EvalRow(labelled.triple(), labelled.column().viewName(),
                    labelled.column().colName(), labelled.variant(),
                    labelled.goldCaliberCode(), det, mod));
        }
        List<EvalRow> done = List.copyOf(rows);
        PathMetrics detMetrics = PathMetrics.of(deterministicName(), done.stream().map(EvalRow::deterministic).toList());
        PathMetrics modMetrics = PathMetrics.of(modelName(), done.stream().map(EvalRow::model).toList());
        return new EvalReport(set.label(), runAt, deterministic.threshold(), set.size(),
                done, detMetrics, modMetrics,
                conclude(detMetrics, modMetrics, set, done));
    }

    /**
     * 确定性路径：按列调用 {@code matchView}，判定规则完全交给引擎本身，
     * 评测这边不重写一遍「过阈值 / 并列最高分 / 无候选」的逻辑——重写一遍就会和线上分叉。
     * 单列调用换来的是<b>逐列精确耗时</b>，而不是整批耗时摊到每列。
     */
    private ColumnOutcome runDeterministic(LabelledColumn labelled, LabelledSampleSet set) {
        long began = System.nanoTime();
        MatchReport report = deterministic.matchView(labelled.column().viewName(),
                List.of(labelled.column()), set.calibers());
        long elapsed = (System.nanoTime() - began) / 1_000_000L;

        if (!report.matched().isEmpty()) {
            MatchCandidate hit = report.matched().get(0).best();
            return outcome(labelled, hit.caliberCode(), hit.path().name(),
                    hit.confidence(), true, "", false, "", elapsed);
        }
        var u = report.unmapped().get(0);
        return outcome(labelled, "", "", u.nearestConfidence(), false, missReason(u.reason()),
                false, "", elapsed);
    }

    /**
     * 模型路径：走真实的降级编排器，模型不可达时的降级标记由它给出。
     *
     * <p><b>模型路径的「挂上了」只认 {@link MatchPath#MODEL}。</b>
     * {@link ModelFallbackMapper} 在模型缺席时会<b>保留确定性结果</b>以保证可用性——
     * 那一步是它作为编排器的职责，但记账时必须从模型路径的账上划掉：
     * 否则模型端点一挂，模型路径就会凭确定性结果刷出满分命中率，
     * 评测结论会反过来骗人。降级丢的是排序精度，不是可用性。
     */
    private ColumnOutcome runModel(LabelledColumn labelled, LabelledSampleSet set) {
        long began = System.nanoTime();
        MappingDraft draft = modelPath.map(labelled.column(), set.calibers());
        long elapsed = (System.nanoTime() - began) / 1_000_000L;

        String degradedFrom = draft.degradedFrom() == null ? "" : draft.degradedFrom().name();
        if (draft.path() == MatchPath.MODEL) {
            return outcome(labelled, draft.caliberCode(), MatchPath.MODEL.name(),
                    draft.best().confidence(), true, "", false, "", elapsed);
        }
        // 没走到 MODEL 分支：本列未由模型给出结果。原因码保留降级类型，
        // 让人一眼看出是「模型连不上」还是「压根没有候选可排」。
        String miss = degradedFrom.isEmpty() ? ColumnOutcome.MISS_NO_CANDIDATE : degradedFrom;
        return outcome(labelled, "", "", 0.0, false, miss,
                draft.needsReview(), degradedFrom, elapsed);
    }

    private static ColumnOutcome outcome(LabelledColumn labelled, String actual, String path,
                                         double conf, boolean mapped, String missReason,
                                         boolean degraded, String degradedFrom, long elapsed) {
        return new ColumnOutcome(labelled.triple(), labelled.column().viewName(),
                labelled.column().colName(), labelled.goldCaliberCode(), actual, path, conf,
                mapped, labelled.correct(actual), missReason, degraded, degradedFrom, elapsed);
    }

    private static String missReason(UnmappedReason reason) {
        if (reason == null) {
            return ColumnOutcome.MISS_NO_HIT;
        }
        return switch (reason) {
            case BELOW_THRESHOLD -> ColumnOutcome.MISS_BELOW_THRESHOLD;
            case AMBIGUOUS -> ColumnOutcome.MISS_AMBIGUOUS;
            default -> ColumnOutcome.MISS_NO_HIT;
        };
    }

    public String deterministicName() {
        return "确定性路径";
    }

    public String modelName() {
        return "模型路径";
    }

    /** 结论段：只说评测能支撑的话，不越界去替阈值策略做决定。 */
    private String conclude(PathMetrics det, PathMetrics mod, LabelledSampleSet set, List<EvalRow> rows) {
        long onlyModel = rows.stream().filter(r -> r.model() != null && r.model().correct()
                && (r.deterministic() == null || !r.deterministic().correct())).count();
        long onlyDet = rows.stream().filter(r -> r.deterministic() != null && r.deterministic().correct()
                && (r.model() == null || !r.model().correct())).count();

        StringBuilder sb = new StringBuilder();
        sb.append("样例集 ").append(set.label()).append("，正例 ").append(set.positiveCount())
                .append(" 列、负例 ").append(set.negativeCount()).append(" 列，置信度阈值 ")
                .append(String.format("%.2f", deterministic.threshold())).append("。\n\n");
        sb.append("确定性路径命中率 ").append(pct(det.hitRate()))
                .append("（正例命中 ").append(pct(det.positiveAccuracy()))
                .append("、负例零误挂 ").append(pct(det.negativeAccuracy())).append("），")
                .append("P50 ").append(det.latencyP50Ms()).append(" ms / P95 ")
                .append(det.latencyP95Ms()).append(" ms。\n");
        sb.append("模型路径命中率 ").append(pct(mod.hitRate()))
                .append("，降级 ").append(mod.degradedCount()).append(" 列（占 ")
                .append(pct(mod.degradedRatio())).append("）。\n\n");
        sb.append("两条路径结论不一致 ").append(count(rows, true)).append(" 列：其中只有模型挂对的 ")
                .append(onlyModel).append(" 列，只有确定性挂对的 ").append(onlyDet)
                .append(" 列。阈值策略应优先看这两类列的置信度分布——它们是「再调一点阈值」")
                .append("与「必须人工确认」之间最省事的分界线。\n");
        sb.append("本报告仅用于给阈值策略提供依据，不写入主数据、不推进口径状态。");
        return sb.toString();
    }

    private static long count(List<EvalRow> rows, boolean divergent) {
        return rows.stream().filter(r -> r.divergent() == divergent).count();
    }

    private static String pct(double v) {
        return String.format("%.1f%%", v * 100);
    }

    /** 供报告与测试引用：模型路径的路径枚举名（{@link MatchPath#MODEL}）。 */
    public static String modelPathEnum() {
        return MatchPath.MODEL.name();
    }
}