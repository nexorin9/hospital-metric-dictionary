package com.hospital.metricdict.bench;

/**
 * 一条基准口径：一个场景名 + 它的验收阈值。
 *
 * <p>阈值挂在场景上而不是散在代码里，是为了让基准报告和测试断言引的是同一份数字。
 */
public record Scenario(String key, String name, String what, double p95ThresholdMs) {

    /** 候选口径集查询：整库拉一遍非废止口径的骨架。 */
    public static final Scenario CANDIDATE_QUERY = new Scenario(
            "candidate_query", "候选口径集查询",
            "展开前取全库非废止口径（expansionCandidates），含 status 过滤与按编码排序",
            250.0);

    /** 表达式展开：解析 → 分面映射 → 逐条候选筛选（含规则判定与拒绝原因）。 */
    public static final Scenario EXPAND = new Scenario(
            "expand", "表达式展开",
            "解析统计表达式并逐条判定候选口径，产出候选集与拒绝原因",
            900.0);

    /** 影响分析：重建依赖图 + 环检测 + 两层下游展开。 */
    public static final Scenario IMPACT = new Scenario(
            "impact", "变更影响分析",
            "对一条口径重建依赖图并检出直接与二层下游，产出影响清单",
            600.0);

    public static Scenario byKey(String key) {
        for (Scenario s : all()) {
            if (s.key().equals(key)) {
                return s;
            }
        }
        throw new IllegalArgumentException("未知基准场景：" + key);
    }

    public static java.util.List<Scenario> all() {
        return java.util.List.of(CANDIDATE_QUERY, EXPAND, IMPACT);
    }

    /**
     * 把三条阈值整体收紧，用于验证「超阈值 → 出可执行提示」这条路径确实走得到，
     * 而不是永远绿灯、提示分支从来没跑过。
     */
    public Thresholds tightened(double factor) {
        return new Thresholds(this.key(), this.p95ThresholdMs() * factor);
    }

    /** 一组阈值：场景 → P95 上限（毫秒）。 */
    public record Thresholds(String scenarioKey, double p95LimitMs) {
    }
}