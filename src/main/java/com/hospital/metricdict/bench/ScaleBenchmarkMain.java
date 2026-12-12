package com.hospital.metricdict.bench;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 规模基准的可执行入口：跑一次 1 万条口径的基准，把报告写到 {@code docs/benchmark.md}。
 *
 * <pre>
 *   java -cp target/classes com.hospital.metricdict.bench.ScaleBenchmarkMain [报告路径] [规模] [种子]
 * </pre>
 *
 * <p>退出码：0 全部达标；1 有场景超阈值（报告仍会落盘，提示在报告第四节）。
 * 这是运维/容量评估的旁路入口，不参与业务状态推进。
 */
public final class ScaleBenchmarkMain {

    private static final int EXIT_OK = 0;
    private static final int EXIT_OVER_THRESHOLD = 1;

    public static void main(String[] args) throws IOException {
        Path target = Paths.get(args.length > 0 ? args[0] : BenchmarkReportWriter.DEFAULT_REPORT_PATH);
        int size = args.length > 1 ? Integer.parseInt(args[1]) : ScaleDataset.DEFAULT_SIZE;
        long seed = args.length > 2 ? Long.parseLong(args[2]) : 20240108L;

        ScaleBenchmark benchmark = ScaleBenchmark.open(size, seed);
        BenchmarkReport report = benchmark.run();

        System.out.println("规模基准：%d 条口径，%d 条依赖边，数据集指纹 %s"
                .formatted(report.dataset().size(), report.dataset().totalEdgeCount(), report.dataset().digest()));
        System.out.println(BenchmarkReportWriter.consoleSummary(report));
        System.out.println("索引命中：%s".formatted(
                report.allIndexesHit() ? String.join("、", report.indexHitNames())
                        : "未命中 " + String.join("、", report.indexMissNames())));
        for (ScenarioResult r : report.results()) {
            for (TuningAdvisor.Hint hint : r.hints()) {
                System.out.println("  [%s] %s".formatted(r.scenario().name(), hint));
            }
        }
        Path written = BenchmarkReportWriter.write(report, target);
        System.out.println("基准报告已写入：%s".formatted(written));

        System.exit(report.allWithinThreshold() ? EXIT_OK : EXIT_OVER_THRESHOLD);
    }

    private ScaleBenchmarkMain() {
    }
}