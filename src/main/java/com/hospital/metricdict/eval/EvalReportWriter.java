package com.hospital.metricdict.eval;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * 对照评测报告导出（Markdown）。
 *
 * <p>报告面向信息科与医保办看，因此<b>表头先说指标名、中文说人话</b>，
 * 代码枚举一律翻译成中文标签——{@code belowThreshold} 这种词出现在给业务人员看的
 * 报告里，等于把「没调好阈值」翻译成了「没调好阈值但没人看得懂」。
 *
 * <p>可复现性靠三样东西兜底：样例集标识、样例列数、运行时间。
 * 少了任何一样，隔一个月再翻这份报告就没人说得清当时跑的是哪一批列。
 *
 * <p>模型不可达时报告<b>照常产出</b>——降级列在明细里带 ⚠ 标记、并计入降级统计，
 * 但绝不会被算成挂载成功。这条是这个类唯一的硬约束。
 */
public final class EvalReportWriter {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private EvalReportWriter() {
    }

    /** 渲染为 Markdown 文本。纯函数，不碰文件系统。 */
    public static String render(EvalReport report) {
        StringBuilder md = new StringBuilder(8192);
        md.append("# 模型路径与确定性路径对照评测报告\n\n");

        // —— 可复现凭据 ——
        md.append("| 项 | 值 |\n|---|---|\n");
        md.append("| 样例集 | ").append(report.sampleSetLabel()).append(" |\n");
        md.append("| 样例列数 | ").append(report.columnCount()).append(" |\n");
        md.append("| 运行时间 | ").append(STAMP.format(report.runAt())).append(" |\n");
        md.append("| 置信度阈值 | ").append(f2(report.threshold())).append(" |\n");
        md.append("| 对照明细条目 | ").append(report.entryCount()).append(" |\n");
        md.append("| 模型降级列数 | ").append(report.degradedCount()).append(" |\n");
        md.append("| 两路径不一致列数 | ").append(report.divergentCount()).append(" |\n\n");

        // —— 一、命中率 ——
        md.append("## 一、命中率对照\n\n");
        md.append("| 指标 | ").append(report.deterministicMetrics().path()).append(" | ")
                .append(report.modelMetrics().path()).append(" |\n");
        md.append("|---|---:|---:|\n");
        row(md, "总列数", report.deterministicMetrics().total(), report.modelMetrics().total());
        row(md, "挂载列数", report.deterministicMetrics().mappedCount(), report.modelMetrics().mappedCount());
        row(md, "挂对列数", report.deterministicMetrics().correctCount(), report.modelMetrics().correctCount());
        row(md, "挂错口径列数", report.deterministicMetrics().wrongCaliberCount(),
                report.modelMetrics().wrongCaliberCount());
        row(md, "命中率", pct(report.deterministicMetrics().hitRate()), pct(report.modelMetrics().hitRate()));
        row(md, "正例命中率", pct(report.deterministicMetrics().positiveAccuracy()),
                pct(report.modelMetrics().positiveAccuracy()));
        row(md, "负例零误挂率", pct(report.deterministicMetrics().negativeAccuracy()),
                pct(report.modelMetrics().negativeAccuracy()));
        md.append('\n');

        md.append("### 未命中原因构成\n\n");
        md.append("| 未命中原因 | ").append(report.deterministicMetrics().path()).append(" | ")
                .append(report.modelMetrics().path()).append(" |\n");
        md.append("|---|---:|---:|\n");
        for (String reason : reasonOrder(report.deterministicMetrics().missReasons(),
                report.modelMetrics().missReasons())) {
            md.append("| ").append(reasonLabel(reason)).append(" | ")
                    .append(countOf(report.deterministicMetrics().missReasons(), reason)).append(" | ")
                    .append(countOf(report.modelMetrics().missReasons(), reason)).append(" |\n");
        }
        md.append('\n');

        // —— 二、耗时 ——
        md.append("## 二、耗时分布（单列判定，P50/P95 用最近秩法）\n\n");
        md.append("| 指标 | ").append(report.deterministicMetrics().path()).append(" | ")
                .append(report.modelMetrics().path()).append(" |\n");
        md.append("|---|---:|---:|\n");
        row(md, "平均耗时 ms", f2(report.deterministicMetrics().latencyAvgMs()),
                f2(report.modelMetrics().latencyAvgMs()));
        row(md, "P50 耗时 ms", f2(report.deterministicMetrics().latencyP50Ms()),
                f2(report.modelMetrics().latencyP50Ms()));
        row(md, "P95 耗时 ms", f2(report.deterministicMetrics().latencyP95Ms()),
                f2(report.modelMetrics().latencyP95Ms()));
        row(md, "最慢单列 ms", report.deterministicMetrics().latencyMaxMs(),
                report.modelMetrics().latencyMaxMs());
        md.append('\n');

        // —— 三、置信度分布 ——
        md.append("## 三、置信度分布（仅统计挂上的列）\n\n");
        md.append("| 置信度区间 | ").append(report.deterministicMetrics().path()).append(" | ")
                .append(report.modelMetrics().path()).append(" |\n");
        md.append("|---|---:|---:|\n");
        for (String bin : PathMetrics.CONFIDENCE_BINS) {
            md.append("| ").append(bin).append(" | ")
                    .append(countOf(report.deterministicMetrics().confidenceHistogram(), bin)).append(" | ")
                    .append(countOf(report.modelMetrics().confidenceHistogram(), bin)).append(" |\n");
        }
        md.append('\n');

        // —— 四、降级 ——
        md.append("## 四、模型降级触发\n\n");
        md.append("| 指标 | 值 |\n|---|---:|\n");
        md.append("| 降级列数 | ").append(report.modelMetrics().degradedCount()).append(" |\n");
        md.append("| 降级比例 | ").append(pct(report.modelMetrics().degradedRatio())).append(" |\n\n");
        if (report.modelMetrics().degradedCount() > 0) {
            md.append("降级列在下方明细里带 `⚠降级` 标记。**降级列一律不计为挂载成功**——")
                    .append("模型缺席时退回的是确定性建议，精度下降不等于挂上了口径。\n\n");
        } else {
            md.append("本次运行未触发降级：模型路径没有列退回确定性结果。\n\n");
        }

        // —— 五、逐列明细 ——
        md.append("## 五、逐列对照明细\n\n");
        md.append("| # | 视图 | 列名 | 变体 | 标注口径 | ").append(report.deterministicMetrics().path())
                .append(" | ").append(report.modelMetrics().path()).append(" | 标记 |\n");
        md.append("|---:|---|---|---|---|---|---|---|\n");
        int i = 1;
        for (EvalRow row : report.rows()) {
            md.append("| ").append(i++)
                    .append(" | ").append(row.viewName())
                    .append(" | ").append(row.colName())
                    .append(" | ").append(row.variant())
                    .append(" | ").append(row.goldCaliberCode().isEmpty() ? "（应挂不上）" : row.goldCaliberCode())
                    .append(" | ").append(label(row.deterministic()))
                    .append(" | ").append(label(row.model()))
                    .append(" | ").append(row.mark())
                    .append(" |\n");
        }
        md.append('\n');

        // —— 六、结论 ——
        md.append("## 六、结论\n\n").append(report.conclusion()).append('\n');
        return md.toString();
    }

    /** 渲染并落盘。父目录不存在时创建。 */
    public static Path write(EvalReport report, Path target) {
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, render(report), StandardCharsets.UTF_8);
            return target;
        } catch (IOException e) {
            throw new UncheckedIOException("对照评测报告写入失败：" + target, e);
        }
    }

    private static String label(ColumnOutcome o) {
        if (o == null) {
            return "—";
        }
        if (o.mapped()) {
            return o.actualCaliberCode() + "(" + o.path() + " " + f2(o.confidence()) + ")";
        }
        return "未挂载/" + reasonLabel(o.missReason());
    }

    private static void row(StringBuilder md, String name, Object det, Object model) {
        md.append("| ").append(name).append(" | ").append(det).append(" | ").append(model)
                .append(" |\n");
    }

    private static int countOf(Map<String, Integer> m, String key) {
        return m == null ? 0 : m.getOrDefault(key, 0);
    }

    /** 未命中原因的固定呈现顺序：两条路径合起来的键，先按编码后按数量补齐。 */
    private static List<String> reasonOrder(Map<String, Integer> det, Map<String, Integer> model) {
        List<String> keys = new java.util.ArrayList<>(List.of(
                ColumnOutcome.MISS_NO_HIT, ColumnOutcome.MISS_BELOW_THRESHOLD,
                ColumnOutcome.MISS_AMBIGUOUS, ColumnOutcome.MISS_NO_CANDIDATE));
        for (Map<String, Integer> m : List.of(
                det == null ? Map.<String, Integer>of() : det,
                model == null ? Map.<String, Integer>of() : model)) {
            for (String k : m.keySet()) {
                if (!keys.contains(k)) {
                    keys.add(k);
                }
            }
        }
        return keys;
    }

    /** 报告用语：代码枚举翻译成中文，避免把内部枚举甩给业务人员。 */
    static String reasonLabel(String code) {
        if (code == null || code.isEmpty()) {
            return "未分类";
        }
        return switch (code) {
            case ColumnOutcome.MISS_NO_HIT -> "四条路径均未命中（noHit）";
            case ColumnOutcome.MISS_BELOW_THRESHOLD -> "命中但低于阈值（belowThreshold）";
            case ColumnOutcome.MISS_AMBIGUOUS -> "并列最高分待择一（ambiguous）";
            case ColumnOutcome.MISS_NO_CANDIDATE -> "模型路径未给出候选（noCandidate）";
            case "NOT_CONFIGURED" -> "模型未配置（NOT_CONFIGURED）";
            case "CONNECTION_REFUSED" -> "模型端点连不上（CONNECTION_REFUSED）";
            case "TIMEOUT" -> "模型调用超时（TIMEOUT）";
            case "SERVER_ERROR" -> "模型端点报错（SERVER_ERROR）";
            case "CLIENT_ERROR" -> "模型请求被拒（CLIENT_ERROR）";
            case "SCHEMA_INVALID" -> "模型返回结构不合法（SCHEMA_INVALID）";
            default -> code;
        };
    }

    private static String pct(double v) {
        return String.format("%.2f%%", v * 100);
    }

    private static String f2(double v) {
        return String.format("%.2f", v);
    }
}
