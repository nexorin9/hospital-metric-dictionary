package com.hospital.metricdict.bench;

import java.util.ArrayList;
import java.util.List;

/**
 * 超阈值时给出<b>可执行</b>的调优提示。
 *
 * <p>提示不写「建议优化性能」这种废话：每条都带上本轮实测到的依据（哪个索引没走
 * 上、候选集多大、影响分析要重建多少节点多少边），以及一条具体的动作（补什么索引、
 * 加什么分页、把范围收到哪一层），让人照着就能改。
 */
public final class TuningAdvisor {

    /** 提示的严重度：{@code blocking} 表示照做前不建议上线。 */
    public record Hint(String action, String reason, String how) {
        @Override
        public String toString() {
            return "【" + action + "】" + reason + "；做法：" + how;
        }
    }

    private final ScaleDataset.Dataset dataset;
    private final int candidateCount;
    private final List<IndexProbe.Hit> indexHits;

    /**
     * @param indexHits 逐条查询的执行计划核对结果。用列表而不是按索引名建表：同一个
     *                  主键要核对两条查询，按名去重会把其中一条悄悄吞掉，
     *                  于是「版本链那条没走主键」这类问题就再也报不出来。
     */
    public TuningAdvisor(ScaleDataset.Dataset dataset, int candidateCount,
                         List<IndexProbe.Hit> indexHits) {
        this.dataset = dataset;
        this.candidateCount = candidateCount;
        this.indexHits = List.copyOf(indexHits);
    }

    /**
     * 逐项判断是否需要给提示；未命中任何一条返回空列表（调用方据此认为无需干预）。
     */
    public List<Hint> advise(ScenarioResult result) {
        List<Hint> hints = new ArrayList<>();
        String scenario = result.scenario().key();

        // 0) 本场景自己超阈值：先把「差在哪」摆出来。这条必须对所有场景生效——
        //    早先只有影响分析那档看阈值，展开与候选集一旦超了反倒一个字都不说，
        //    「超阈值必给提示」就成了空话。
        if (!result.withinThreshold()) {
            hints.add(new Hint("定位瓶颈",
                    "%s 的 P95 实测 %.3fms，超出验收阈值 %.0fms（余量 %.3fms）"
                            .formatted(result.scenario().name(), result.stats().p95Ms(),
                                    result.threshold(), result.headroomMs()),
                    "先分清是候选集太大还是逐条判定慢：按业务域把候选集过滤到 1~3 层后重跑本基准，"
                            + "对比候选集规模与 P95 的变化，确认哪一段占了主要时间再动手"));
        }

        // 1) 索引没走上 → 补索引。名字与说明来自 IndexProbe，不写死。
        for (IndexProbe.Hit hit : indexHits) {
            if (!hit.used()) {
                hints.add(new Hint("补索引",
                        "执行计划未命中 " + hit.indexName() + "，这条查询当前走的是别的路径：" + hit.statement(),
                        "核对查询谓词与 " + hit.indexName() + " 的列序是否一致；不一致则按 EXPLAIN 显示的路径补一条"
                                + "覆盖该谓词的索引，再重跑本基准对比 P95"));
            }
        }

        // 2) 候选集大到撑不住 → 分页或限定层级。
        if (candidateCount > 3_000) {
            hints.add(new Hint("分页",
                    "候选口径集一次返回 " + candidateCount + " 条，展开要逐条判定，耗时随候选数线性涨",
                    "在展开入口把候选集改成按键分页取用（默认每页 500 条），"
                            + "或先按业务域过滤再展开，避免整库进内存"));
        }
        if (dataset.size() >= 10_000) {
            hints.add(new Hint("限定层级范围",
                    "本轮数据集已达 " + dataset.size() + " 条，按层级分成 "
                            + ScaleChainStats.depthHint(dataset) + "，带上层级条件会退化成逐条上溯",
                    "统计员按业务域限定到 1~3 层再展开；层级条件的命中应在候选集过滤阶段完成，"
                            + "不要留到逐条判定时再去查祖先"));
        }

        // 3) 影响分析图规模提示：重建全图的代价随节点/边同步涨。
        if ("impact".equals(scenario) && result.stats().p95Ms() > result.threshold() * 0.8) {
            hints.add(new Hint("缓存依赖图",
                    "影响分析每次调用都重建依赖图（" + dataset.totalEdgeCount() + " 条边），P95 已达阈值八成",
                    "按增量失效重建——口径状态或版本变动时才更新图，"
                            + "只读查询复用内存中的图；变更入口记得显式置脏"));
        }

        return hints;
    }

    /** 给报告用的一句话结论。 */
    public String conclusion(ScenarioResult result) {
        List<Hint> hints = advise(result);
        if (hints.isEmpty()) {
            return "P95 " + result.stats().p95Ms() + "ms 达标（阈值 " + result.threshold()
                    + "ms），本轮无需调优。";
        }
        StringBuilder sb = new StringBuilder("P95 " + result.stats().p95Ms() + "ms "
                + (result.withinThreshold() ? "虽在阈值内但已偏紧" : "超阈值 " + result.threshold() + "ms")
                + "，建议：");
        hints.forEach(h -> sb.append('\n').append("  - ").append(h));
        return sb.toString();
    }

    /** 层级深度提示文案：从数据集实际结构算，避免写死。 */
    static final class ScaleChainStats {
        private ScaleChainStats() {
        }

        static String depthHint(ScaleDataset.Dataset dataset) {
            return dataset.chainCount() + " 条链";
        }
    }
}