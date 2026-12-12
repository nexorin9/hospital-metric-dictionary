package com.hospital.metricdict.unmapped;

import java.util.List;

/**
 * 界面区块的只读视图模型：把清单行摊平成模板直接能用的字符串，
 * 不带任何 Spring 依赖，便于导出件与页面复用同一份措辞。
 *
 * <p>每行都显式给出 {@code targetCode}（恒为空串）这一格——页面上留一个空列，
 * 是为了让「这列没有口径」成为看得见的界面事实，而不是让人从「没匹配上」四个字去猜。
 */
public record UnmappedListViewBlock(String sectionTitle, String viewName, int totalColumns,
                                    int unmappedCount, boolean undecided, double threshold,
                                    List<ReasonCount> reasonBreakdown, List<UnmappedRowView> rows) {

    /** 一行清单在界面上的样子。 */
    public record UnmappedRowView(String triple, int colOrdinal, String colName,
                                  String failureCode, String failureReason,
                                  String attemptedSummary, String reasonText,
                                  String nearestText, String sampleShape, String detail,
                                  String targetCode, boolean decided) {
    }

    /** 原因分布，供界面区块头部一句「共 N 列：甲 x 条、乙 y 条」。 */
    public record ReasonCount(String reason, String reasonText, int count) {
    }

    public static UnmappedListViewBlock of(UnmappedList list) {
        List<UnmappedRowView> rows = list.entries().stream()
                .map(UnmappedListViewBlock::rowOf)
                .toList();
        List<ReasonCount> breakdown = list.reasonCounts().entrySet().stream()
                .map(e -> new ReasonCount(e.getKey().name(), e.getKey().zh(), e.getValue()))
                .filter(c -> c.count() > 0)
                .toList();
        return new UnmappedListViewBlock(list.sectionTitle(), list.viewName(), list.totalColumns(),
                list.size(), list.hasUndecided(), list.threshold(), breakdown, rows);
    }

    private static UnmappedRowView rowOf(UnmappedEntry e) {
        String nearest = e.nearestCaliberCode().isEmpty()
                ? "无"
                : String.format("%s（%.2f，仅供参考，非挂载结果）", e.nearestCaliberCode(), e.nearestConfidence());
        return new UnmappedRowView(e.triple(), e.colOrdinal(), e.colName(),
                e.failureCode().name(), e.failureCode().zh(), e.attemptedSummary(),
                e.reason().zh(), nearest, e.sampleShape(), e.detail(),
                e.targetCode(), e.decided());
    }

    /** 头部一句话：本视图共 N 列，其中 M 列挂不上。 */
    public String headline() {
        return String.format("本视图共 %d 列，其中 %d 列挂不上", totalColumns, unmappedCount);
    }
}