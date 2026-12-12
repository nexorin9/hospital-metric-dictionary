package com.hospital.metricdict.bench;

import java.util.List;
import java.util.Map;

/**
 * 一次基准跑完的完整结果：数据集规模 + 三个场景的分位 + 索引命中情况。
 *
 * <p>报告对象只装事实，不做判断；判断（是否超阈值、该给什么提示）已经落在
 * {@link ScenarioResult} 与 {@link TuningAdvisor} 里，渲染时直接取。
 */
public record BenchmarkReport(ScaleDataset.Dataset dataset, List<ScenarioResult> results,
                              List<IndexProbe.Hit> indexHits) {

    public BenchmarkReport {
        results = List.copyOf(results);
        indexHits = List.copyOf(indexHits);
    }

    public ScenarioResult result(Scenario scenario) {
        return results.stream()
                .filter(r -> r.scenario().key().equals(scenario.key()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("报告里没有场景：" + scenario.key()));
    }

    /** 三条路径是否全部达标。 */
    public boolean allWithinThreshold() {
        return results.stream().allMatch(ScenarioResult::withinThreshold);
    }

    /** 三条热路径的索引是否全部命中。 */
    public boolean allIndexesHit() {
        return indexHits.stream().allMatch(IndexProbe.Hit::used);
    }

    public List<String> indexHitNames() {
        return indexHits.stream().filter(IndexProbe.Hit::used).map(IndexProbe.Hit::indexName).toList();
    }

    public List<String> indexMissNames() {
        return indexHits.stream().filter(h -> !h.used()).map(IndexProbe.Hit::indexName).toList();
    }

    /** 供断言与报告共用的场景速查。 */
    public Map<String, ScenarioResult> byScenarioKey() {
        Map<String, ScenarioResult> map = new java.util.LinkedHashMap<>();
        results.forEach(r -> map.put(r.scenario().key(), r));
        return map;
    }

    public TuningAdvisor advisor(int candidateCount) {
        return new TuningAdvisor(dataset, candidateCount, indexHits);
    }
}