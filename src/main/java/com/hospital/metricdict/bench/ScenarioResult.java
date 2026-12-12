package com.hospital.metricdict.bench;

import java.util.List;

/**
 * 一个场景的实测结果。
 *
 * @param scenario   场景定义（含验收阈值）
 * @param stats      分位统计
 * @param threshold  本次采用的 P95 上限
 * @param workload   本轮实际工作量说明（如「展开 8654 条候选」），写进报告便于核对
 * @param hints      超阈值时给出的可执行提示；未超阈值为空
 */
public record ScenarioResult(Scenario scenario, LatencyStats stats, double threshold,
                             String workload, List<TuningAdvisor.Hint> hints) {

    public ScenarioResult {
        hints = List.copyOf(hints);
    }

    /** P95 是否越线（含等于视为未超，避免浮点上「刚好压线」被判失败）。 */
    public boolean withinThreshold() {
        return stats.p95Ms() <= threshold;
    }

    /** 余量：阈值减去 P95。正数表示还有多少空间，负数表示超了多少。 */
    public double headroomMs() {
        return Math.round((threshold - stats.p95Ms()) * 1000.0) / 1000.0;
    }

    public String verdict() {
        return withinThreshold() ? "达标" : "超阈值";
    }
}