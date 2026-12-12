package com.hospital.metricdict.unmapped;

import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.UnmappedColumn;
import com.hospital.metricdict.mapping.UnmappedReason;

import java.util.List;
import java.util.Objects;

/**
 * 「挂不上的列」清单里的一行：一列导出表头为什么没能挂上口径，以及试过什么。
 *
 * <p><b>本类最重要的一个方法叫 {@link #targetCode()}，它永远返回空串。</b>
 * 清单存在的意义就是让「凑一条最近邻」这件事在代码层面没有落脚点：
 * 清单行不是映射，导出的 {@code target_code} 列恒为空，仓储层也不会读它落库。
 * 要给这一列口径，只能先走处置流转（补充别名 / 新建口径 / 标记不适用）留下审计，
 * 再由确认流程重新挂载。
 *
 * <p>行内只带样例形态摘要（条数与长度区间），不带任何样例原文；
 * 样例原文在登记环节已过 {@code DeidentificationGuard}，清单不再二次外泄。
 */
public record UnmappedEntry(String viewName, int colOrdinal, String colName,
                            UnmappedReason reason, MatchFailureCode failureCode,
                            List<AttemptedPath> attemptedPaths,
                            String nearestCaliberCode, double nearestConfidence,
                            String sampleShape, String detail) {

    public UnmappedEntry {
        if (viewName == null || viewName.isBlank()) {
            throw new IllegalArgumentException("视图名不得为空");
        }
        if (colOrdinal < 1) {
            throw new IllegalArgumentException("列序号自 1 起：" + colOrdinal);
        }
        if (colName == null || colName.isBlank()) {
            throw new IllegalArgumentException("列名不得为空");
        }
        Objects.requireNonNull(reason, "挂不上原因不得为空");
        Objects.requireNonNull(failureCode, "挂不上原因码不得为空");
        attemptedPaths = attemptedPaths == null ? List.of() : List.copyOf(attemptedPaths);
        nearestCaliberCode = nearestCaliberCode == null ? "" : nearestCaliberCode;
        sampleShape = sampleShape == null ? "" : sampleShape;
        detail = detail == null ? "" : detail;
    }

    /** 由匹配结果里的未挂载列构造清单行（路径痕迹与样例形态摘要另行补齐）。 */
    public static UnmappedEntry from(UnmappedColumn column, List<AttemptedPath> paths,
                                     String sampleShape) {
        return new UnmappedEntry(
                column.column().viewName(),
                column.column().colOrdinal(),
                column.column().colName(),
                column.reason(),
                reasonCodeOf(column.reason()),
                paths,
                column.nearestCaliberCode(),
                column.nearestConfidence(),
                sampleShape,
                column.detail());
    }

    /** 列实体三元组，与口径对照表同键，便于两片清单对齐核对。 */
    public String triple() {
        return viewName + "#" + colOrdinal + "#" + colName;
    }

    /**
     * 禁止兜底的数据层断言：挂不上的列没有目标口径，且此方法不接受任何参数，
     * 因此调用方无法把最近邻塞进来。
     */
    public String targetCode() {
        return "";
    }

    /** 是否本列本轮已判定（{@code UNDECIDED} 为否）。 */
    public boolean decided() {
        return reason.decided();
    }

    /** 该列是否至少被试过一条路径。 */
    public boolean anyAttempted() {
        return attemptedPaths.stream().anyMatch(AttemptedPath::attempted);
    }

    /** 只把已尝试的路径拼成一行文本，给界面区块与导出列复用。 */
    public String attemptedSummary() {
        if (attemptedPaths.isEmpty()) {
            return "无路径痕迹";
        }
        StringBuilder sb = new StringBuilder();
        for (AttemptedPath p : attemptedPaths) {
            if (sb.length() > 0) {
                sb.append('；');
            }
            sb.append(p.trace());
        }
        return sb.toString();
    }

    private static MatchFailureCode reasonCodeOf(UnmappedReason reason) {
        return switch (reason) {
            case NO_HIT -> MatchFailureCode.NO_CANDIDATE;
            case BELOW_THRESHOLD -> MatchFailureCode.BELOW_PATH_THRESHOLD;
            case AMBIGUOUS -> MatchFailureCode.TOP_TIE;
            case UNDECIDED -> MatchFailureCode.UPSTREAM_UNDECIDED;
        };
    }

    /** 样例形态摘要：只报条数与长度区间，不带样例原文。 */
    public static String shapeOf(ExportColumn column) {
        List<String> samples = column.sampleValues();
        if (samples == null || samples.isEmpty()) {
            return "无样例";
        }
        int maxLen = 0;
        int blank = 0;
        for (String s : samples) {
            if (s == null || s.isBlank()) {
                blank++;
                continue;
            }
            maxLen = Math.max(maxLen, s.length());
        }
        String shape = String.format("%d 条样例，最长 %d 字符", samples.size(), maxLen);
        return blank > 0 ? shape + String.format("，其中 %d 条为空值", blank) : shape;
    }
}