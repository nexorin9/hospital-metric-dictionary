package com.hospital.metricdict.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 把基准结果写成 {@code docs/benchmark.md}。
 *
 * <p>报告只写实测到的东西：规模、分位、阈值、执行计划命中、以及超阈值时的可执行
 * 提示。没有实测出来的数字一律不写，也不替用户下「已优化」之类的结论。
 */
public final class BenchmarkReportWriter {

    /** 默认落盘位置（相对项目根）。 */
    public static final String DEFAULT_REPORT_PATH = "docs/benchmark.md";

    private BenchmarkReportWriter() {
    }

    /** 渲染成 Markdown 文本。 */
    public static String render(BenchmarkReport report) {
        ScaleDataset.Dataset data = report.dataset();
        StringBuilder sb = new StringBuilder();

        sb.append("# 规模基准报告\n\n");
        sb.append("本报告由 `ScaleBenchmark` 在**内存 H2 的脱敏数据集**上跑出，数据仅属测试数据层，")
                .append("不是最终对接面，也不接触院内库；院内凭据一律从环境变量注入。\n\n");

        sb.append("## 一、本轮数据集\n\n");
        sb.append("| 项 | 值 |\n|---|---|\n");
        sb.append("| 口径条目总数 | %d 条 |\n".formatted(data.size()));
        sb.append("| 不同口径编码 | %d 个 |\n".formatted(distinctCodes(data)));
        sb.append("| 层级链 | %d 条 |\n".formatted(data.chainCount()));
        sb.append("| 登记声明依赖边 | %d 条 |\n".formatted(data.declaredEdgeCount()));
        sb.append("| 派生规则依赖边 | %d 条 |\n".formatted(data.derivedEdgeCount()));
        sb.append("| 依赖边合计 | %d 条 |\n".formatted(data.totalEdgeCount()));
        sb.append("| 数据集内容指纹 | `%s` |\n\n".formatted(data.digest()));
        sb.append("同一规模、同一种子必得同一份数据集，指纹相同即证明可复现；换种子指纹即变。\n\n");

        sb.append("## 二、时延基准（P50 / P95）\n\n");
        sb.append("| 场景 | 本轮工作量 | 样本数 | 最快 | P50 | P95 | 最慢 | 验收阈值(P95) | 结论 |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|\n");
        for (ScenarioResult r : report.results()) {
            LatencyStats s = r.stats();
            sb.append("| %s | %s | %d | %.3f ms | %.3f ms | %.3f ms | %.3f ms | %.0f ms | %s（余量 %.3f ms） |\n"
                    .formatted(r.scenario().name(), r.workload(), s.count(),
                            s.minMs(), s.p50Ms(), s.p95Ms(), s.maxMs(),
                            r.threshold(), r.verdict(), r.headroomMs()));
        }
        sb.append('\n');
        sb.append("只取 P50 与 P95 作为验收依据：平均值会被偶发的 GC 与首轮 JIT 编译带偏，")
                .append("P50 说明常态、P95 说明用户最坏要等多久。\n\n");
        sb.append("阈值取「本机实测基线的 2 倍」——既留出不同机器、不同 JDK 的余量，")
                .append("又能在出现数量级的回退时立刻报出来。\n\n");

        sb.append("### 场景说明\n\n");
        for (ScenarioResult r : report.results()) {
            sb.append("- **%s**（`%s`）：%s\n".formatted(
                    r.scenario().name(), r.scenario().key(), r.scenario().what()));
        }
        sb.append('\n');

        sb.append("## 三、索引命中验证\n\n");
        sb.append("| 索引 | 是否命中 | 服务的查询 | 执行计划 |\n|---|---|---|---|\n");
        for (IndexProbe.Hit hit : report.indexHits()) {
            sb.append("| `%s` | %s | `%s` | `%s` |\n".formatted(
                    hit.indexName(), hit.used() ? "命中" : "**未命中**",
                    hit.statement(), hit.planLine()));
        }
        sb.append('\n');
        if (report.allIndexesHit()) {
            sb.append("各条热路径均已走上预期索引：`(status, updated_at)` 服务待确认与废止队列；")
                    .append("`(caliber_code, version)` 由主键自身承担版本链回溯与展开主路径的候选集排序——")
                    .append("此前另建的同列序索引在实测执行计划里从未被选中，本轮已随 DDL 撤掉，")
                    .append("省下一份存储与一次写放大。\n\n");
        } else {
            sb.append("存在未命中的索引，详见下方「可执行调优提示」，**不建议在补完前按当前规模上线**。\n\n");
        }

        sb.append("## 四、可执行调优提示\n\n");
        boolean anyHint = false;
        for (ScenarioResult r : report.results()) {
            if (r.hints().isEmpty()) {
                continue;
            }
            anyHint = true;
            sb.append("### %s\n\n".formatted(r.scenario().name()));
            for (TuningAdvisor.Hint hint : r.hints()) {
                sb.append("- **%s**：%s\n  - 做法：%s\n".formatted(hint.action(), hint.reason(), hint.how()));
            }
            sb.append('\n');
        }
        if (!anyHint) {
            sb.append("本轮无超阈值项，三条路径均达标，无需调优。\n\n");
        }

        sb.append("## 五、复现方式\n\n");
        sb.append("```bash\n");
        sb.append("# 跑一次 1 万条规模的基准并覆盖本报告\n");
        sb.append("java -cp target/classes com.hospital.metricdict.bench.ScaleBenchmarkMain %s\n".formatted(
                BenchmarkReportWriter.DEFAULT_REPORT_PATH));
        sb.append("```\n\n");
        sb.append("阈值可在 `Scenario` 中调整；数据集规模与种子在 `ScaleBenchmark.open(size, seed)`。")
                .append("报告里所有数字都来自同一次运行，重跑后可逐格对照。\n");

        return sb.toString();
    }

    /** 渲染并写盘，返回落盘路径。 */
    public static Path write(BenchmarkReport report, Path target) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(target, render(report), StandardCharsets.UTF_8);
        return target;
    }

    private static int distinctCodes(ScaleDataset.Dataset data) {
        return (int) data.calibers().stream()
                .map(com.hospital.metricdict.caliber.Caliber::caliberCode).distinct().count();
    }

    /** 控制台一行摘要，供命令行运行时直接看结论。 */
    public static String consoleSummary(BenchmarkReport report) {
        List<String> parts = report.results().stream()
                .map(r -> "%s %s（阈值 %.0fms，余量 %.3fms）".formatted(
                        r.scenario().name(), r.stats().summary(), r.threshold(), r.headroomMs()))
                .toList();
        return String.join("；", parts);
    }
}