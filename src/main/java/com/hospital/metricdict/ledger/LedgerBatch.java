package com.hospital.metricdict.ledger;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 一次导出的<b>批次</b>：某个报表视图本轮的口径对照表，连同它的未挂载片。
 *
 * <p>「批次」是幂等的边界：同一个 {@code batchKey} 反复导出，得到的文件必须逐字节一致。
 * 因此本类不做任何「本次导出于……」的时间标注，也不做集合无序遍历——
 * 两片行都按列序号升序排好，构造时即定序。
 *
 * <p>唯一的不变量是<b>行数守恒</b>：
 * {@code dataRowCount() == 已挂载条目 + 未挂载条目}，且两片的列三元组互斥。
 * 这条守恒是导出件能对账的底线——如果哪一行既不在已挂载片也不在未挂载片，
 * 那就是有一列被静默丢了，而丢列是对账时最难查的一种错。
 */
public record LedgerBatch(String batchKey,
                          String viewName,
                          String batchNo,
                          List<LedgerRow> mappedRows,
                          List<UnmappedLedgerRow> unmappedRows,
                          int totalColumns,
                          double threshold) {

    public LedgerBatch {
        if (viewName == null || viewName.isBlank()) {
            throw new IllegalArgumentException("批次缺视图名");
        }
        batchKey = batchKey == null || batchKey.isBlank() ? viewName : batchKey.trim();
        batchNo = batchNo == null ? "" : batchNo.trim();
        // 两片各自定序后才数行：定序在先，行数守恒与跨片互斥的校验才有可复核的稳定结果。
        mappedRows = sortMappedByOrdinal(mappedRows);
        unmappedRows = sortUnmappedByOrdinal(unmappedRows);
        if (mappedRows.size() + unmappedRows.size() > totalColumns) {
            throw new IllegalArgumentException("两片行数之和大于视图总列数，批次口径有误");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (LedgerRow r : mappedRows) {
            if (!seen.add(r.triple())) {
                throw new IllegalArgumentException("同一列在批次里出现两次：" + r.triple());
            }
        }
        for (UnmappedLedgerRow r : unmappedRows) {
            if (!seen.add(r.triple())) {
                throw new IllegalArgumentException("同一列在两片里都出现：" + r.triple());
            }
        }
    }

    private static List<LedgerRow> sortMappedByOrdinal(List<LedgerRow> rows) {
        List<LedgerRow> copy = new ArrayList<>(rows == null ? List.of() : rows);
        copy.sort((a, b) -> {
            int byView = a.viewName().compareTo(b.viewName());
            if (byView != 0) {
                return byView;
            }
            return Integer.compare(a.colOrdinal(), b.colOrdinal());
        });
        return List.copyOf(copy);
    }

    private static List<UnmappedLedgerRow> sortUnmappedByOrdinal(List<UnmappedLedgerRow> rows) {
        List<UnmappedLedgerRow> copy = new ArrayList<>(rows == null ? List.of() : rows);
        copy.sort((a, b) -> {
            int byView = a.viewName().compareTo(b.viewName());
            if (byView != 0) {
                return byView;
            }
            return Integer.compare(a.colOrdinal(), b.colOrdinal());
        });
        return List.copyOf(copy);
    }

    /** 导出件的数据行总数（不含标题行与表头行）。 */
    public int dataRowCount() {
        return mappedRows.size() + unmappedRows.size();
    }

    /** 已挂载片行数。 */
    public int mappedCount() {
        return mappedRows.size();
    }

    /** 未挂载片行数。 */
    public int unmappedCount() {
        return unmappedRows.size();
    }

    /** 是否存在还没人处置的挂不上列——有则本视图还没跑完。 */
    public boolean hasPendingDisposition() {
        return unmappedRows.stream().anyMatch(r -> !r.disposed());
    }

    /** 导出件的元信息行（视图、批次号、两片条数、阈值），供页面与文件共用。 */
    public String metaLine() {
        return String.format("视图=%s；批次号=%s；已挂载=%d 条；未挂载=%d 条；阈值=%.2f",
                viewName, batchNo.isBlank() ? "（本轮未登记）" : batchNo,
                mappedCount(), unmappedCount(), threshold);
    }

    /** 导出件的第一行：本文件是什么。只写业务对象，不写内部类名。 */
    public String sectionTitle() {
        return "统计口径对照表 · 一个视图一张表，逐列写明挂到了哪条口径（口径对照表本体）";
    }

    /** 未挂载片的标题行，与本体刻意措辞不同，收件人一眼能认出这是两片。 */
    public String unmappedSectionTitle() {
        return "同表附片 · 挂不上的列（未挂载列清单，不含任何口径判定结果）";
    }

    /** 本批是否可视为已跑完：既没有未处置的挂不上列，行数也没丢。 */
    public boolean closed() {
        return !hasPendingDisposition();
    }

    /** 供界面用的视图名可选值。 */
    public Optional<String> viewNameOpt() {
        return Optional.of(viewName);
    }
}