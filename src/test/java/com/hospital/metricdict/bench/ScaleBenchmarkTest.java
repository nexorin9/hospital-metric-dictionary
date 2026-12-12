package com.hospital.metricdict.bench;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规模基准验收：数据集可复现、三条路径都有 P50/P95 且在阈值内、索引真的被走上、
 * 超阈值时给出的是可执行提示而不是空话、报告能落盘且带齐这几格数字。
 *
 * <p>数据全部留在内存 H2，只属测试数据层，不接触院内库。
 */
class ScaleBenchmarkTest {

    @Test
    @DisplayName("同规模同种子必得同一份数据集，换种子必变")
    void datasetIsReproducible() {
        ScaleDataset.Dataset a = ScaleDataset.generate(300, 42L);
        ScaleDataset.Dataset b = ScaleDataset.generate(300, 42L);
        ScaleDataset.Dataset c = ScaleDataset.generate(300, 43L);

        assertEquals(a.digest(), b.digest(), "同种子两次生成应当完全一致");
        assertFalse(a.digest().equals(c.digest()), "换种子后指纹应当变化");
        assertEquals(300, a.size());
        assertEquals(a.declaredEdgeCount() + a.derivedEdgeCount(), a.totalEdgeCount());
        assertTrue(a.derivedEdgeCount() > 0, "派生规则边应当不为空，否则影响分析只测到一半");
    }

    @Test
    @DisplayName("三条热路径的索引都在执行计划里被走上")
    void indexPlanHitsExpectedIndexes() throws IOException {
        ScaleBenchmark bench = ScaleBenchmark.open(600, 7L);
        BenchmarkReport report = bench.run();

        // 断言落在 matchedToken 上而不是索引名上：主键在 H2 的执行计划里被报成
        // PRIMARY_KEY_4，而不是建表时写的 pk_caliber，按名字比对会把「明明走了主键」
        // 误判成未命中。
        assertEquals(3, report.indexHits().size());
        assertTrue(report.allIndexesHit(), "未命中的索引：" + report.indexMissNames());
        for (IndexProbe.Hit hit : report.indexHits()) {
            assertTrue(hit.used(), hit.statement() + " 未命中 " + hit.indexName()
                    + "，实际计划：" + hit.planLine());
            assertNotNull(hit.matchedToken(), "命中时应记录下实际出现的标识");
        }
    }

    @Test
    @DisplayName("小规模下三条路径都跑出分位数并在阈值内")
    void smallScaleMeetsThresholds() throws IOException {
        BenchmarkReport report = ScaleBenchmark.open(600, 7L).run();

        assertEquals(3, report.results().size());
        for (ScenarioResult r : report.results()) {
            assertTrue(r.stats().count() > 0, r.scenario().name() + " 没有采到样本");
            assertTrue(r.stats().p50Ms() > 0, r.scenario().name() + " 的 P50 应为正");
            assertTrue(r.stats().p95Ms() >= r.stats().p50Ms(),
                    r.scenario().name() + " 的 P95 不应小于 P50");
            assertTrue(r.withinThreshold(),
                    "%s P95 %.3fms 超阈值 %.0fms".formatted(r.scenario().name(), r.stats().p95Ms(), r.threshold()));
        }
        assertTrue(report.allWithinThreshold());
    }

    @Test
    @DisplayName("1 万条口径规模跑得出 P50/P95，报告数字齐全")
    void tenThousandCalibersProducesQuantiles() throws IOException {
        BenchmarkReport report = ScaleBenchmark.openDefault().run();

        assertEquals(ScaleDataset.DEFAULT_SIZE, report.dataset().size());
        assertEquals(10_000, report.dataset().size());
        for (ScenarioResult r : report.results()) {
            LatencyStats s = r.stats();
            assertTrue(s.minMs() <= s.p50Ms() && s.p50Ms() <= s.p95Ms() && s.p95Ms() <= s.maxMs(),
                    r.scenario().name() + " 分位顺序不对：" + s.summary());
            assertTrue(s.p95Ms() > 0, r.scenario().name() + " 的 P95 应为正");
        }
        assertTrue(report.result(Scenario.IMPACT).workload().contains("节点"),
                "影响分析的工作量说明应带上图规模");
    }

    @Test
    @DisplayName("超阈值时报「超阈值」并给出带做法的提示")
    void overThresholdYieldsActionableHints() throws IOException {
        Map<Scenario, Double> tight = Map.of(
                Scenario.EXPAND, 0.001,
                Scenario.CANDIDATE_QUERY, 0.001);
        BenchmarkReport report = ScaleBenchmark.open(600, 7L).run(tight);

        ScenarioResult expand = report.result(Scenario.EXPAND);
        assertFalse(expand.withinThreshold(), "阈值收到 0.001ms 应判超阈值");
        assertEquals("超阈值", expand.verdict());
        assertTrue(expand.headroomMs() < 0, "超阈值时余量应为负");

        assertFalse(expand.hints().isEmpty(), "超阈值必须给出提示");
        for (TuningAdvisor.Hint hint : expand.hints()) {
            assertFalse(hint.action().isBlank(), "提示要有动作名");
            assertFalse(hint.reason().isBlank(), "提示要有依据");
            assertFalse(hint.how().isBlank(), "提示要有具体做法");
        }
        // 候选集超 3000 条那档：小规模数据集不一定触发，用规模档的提示文案单测。
        TuningAdvisor big = new TuningAdvisor(
                ScaleDataset.generate(ScaleDataset.DEFAULT_SIZE, 1L), 9_999, List.of());
        assertTrue(big.advise(expand).stream().anyMatch(h -> "分页".equals(h.action())),
                "候选集 9999 条应提示分页");
        assertTrue(big.advise(expand).stream().anyMatch(h -> "限定层级范围".equals(h.action())),
                "1 万条规模应提示限定层级范围");
    }

    @Test
    @DisplayName("报告能落盘，含 P50/P95、规模、索引命中三处")
    void reportRendersAndWrites(@TempDir Path dir) throws IOException {
        BenchmarkReport report = ScaleBenchmark.open(600, 7L).run(Map.of(Scenario.EXPAND, 0.001));
        Path written = BenchmarkReportWriter.write(report, dir.resolve("docs").resolve("benchmark.md"));

        assertTrue(Files.exists(written) && Files.size(written) > 0, "报告应当已落盘且非空");
        String md = Files.readString(written);
        assertTrue(md.contains("P50"), "报告应给出 P50");
        assertTrue(md.contains("P95"), "报告应给出 P95");
        assertTrue(md.contains("600"), "报告应带上本轮数据集规模");
        assertTrue(md.contains("idx_caliber_status_updated"), "报告应列出索引命中验证");
        assertTrue(md.contains("超阈值"), "报告应如实标出超阈值项");
        assertTrue(md.contains(BenchmarkReportWriter.DEFAULT_REPORT_PATH), "报告应写明复现命令");
    }

    @Test
    @DisplayName("报告里没有的场景取不到")
    void unknownScenarioRejected() throws IOException {
        BenchmarkReport report = ScaleBenchmark.open(200, 7L).run(Map.of(Scenario.EXPAND, 1_000_000.0));
        // run() 固定产出三条路径，直接改写 results 验证缺失场景会被挡下。
        BenchmarkReport trimmed = new BenchmarkReport(report.dataset(),
                report.results().subList(0, 1), report.indexHits());
        assertThrows(IllegalArgumentException.class, () -> trimmed.result(Scenario.IMPACT));
    }

    @Test
    @DisplayName("分位数按最近秩取，不做插值，报告里的数字可手工复算")
    void percentilesAreRecomputable() {
        // 采样单位是纳秒（System.nanoTime），对外一律换算成毫秒小数返回，
        // 所以这里传纳秒、断言 double。
        LatencyStats s = LatencyStats.of(10_000_000L, 20_000_000L, 30_000_000L, 40_000_000L, 50_000_000L);
        assertEquals(5, s.count());
        assertEquals(10.0, s.minMs(), 0.001);
        assertEquals(50.0, s.maxMs(), 0.001);
        assertEquals(30.0, s.p50Ms(), 0.001);
        assertEquals(50.0, s.p95Ms(), 0.001);
        assertTrue(s.summary().contains("P50"));
        assertNotNull(s.asRow());
    }
}