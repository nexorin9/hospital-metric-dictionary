package com.hospital.metricdict.ledger;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 口径对照表导出：一次导出一个 {@link LedgerBatch}，文件内含两片。
 *
 * <p>两片写进<b>同一个</b>文件，但绝不混行：
 * <ul>
 *   <li>本体写 {@link LedgerColumnSpec#MAPPED_COLUMNS} 的列，每行都是一条可用映射；</li>
 *   <li>附片写 {@link LedgerColumnSpec#UNMAPPED_COLUMNS} 的列，每行都是「还没有结论」；</li>
 *   <li>两片各自有标题行与表头行，标题措辞刻意不同（{@link LedgerBatch#sectionTitle()}
 *       vs {@link LedgerBatch#unmappedSectionTitle()}），表头列名也不重名。</li>
 * </ul>
 * 收到文件的人在 Excel 里一排序也不会把「还没结论」的行混进映射表。
 *
 * <p><b>幂等</b>：同批次重复导出必须逐字节一致。因此正文里不写「本次导出于……」这类
 * 挂钟时间戳，只写业务事实（口径生效期间、人工确认时间、处置时间，都是被确认那一刻
 * 记下来的固定值），行序在 {@link LedgerBatch} 构造时即按列序号定死，
 * 文件名也只由视图名与批次键推出。差一秒再导一次，得到的是同一个文件。
 *
 * <p>编码沿用院内台账惯例：UTF-8 BOM + {@code \n} 换行，Excel 直接双击不乱码。
 */
public final class LedgerExporter {

    /** Excel 直接双击不乱码所需 BOM。 */
    public static final String UTF8_BOM = "﻿";

    /** 换行固定为 LF，避免不同机器导出的同一批次因换行符不同而对不上。 */
    public static final String NEWLINE = "\n";

    private static final DateTimeFormatter CONFIRMED_AT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(java.time.ZoneId.systemDefault());

    private LedgerExporter() {
    }

    /** 导出正文（含两片的标题行、元信息行与表头行）。 */
    public static String export(LedgerBatch batch) {
        if (batch == null) {
            throw new IllegalArgumentException("导出批次不得为空");
        }
        StringBuilder sb = new StringBuilder();

        // ---- 第一片：口径对照表本体 ----
        section(sb, batch.sectionTitle(), batch.metaLine());
        sb.append(String.join(",", LedgerColumnSpec.mappedHeaders())).append(NEWLINE);
        for (LedgerRow r : batch.mappedRows()) {
            sb.append(String.join(",", mappedRow(r))).append(NEWLINE);
        }

        // ---- 第二片：挂不上的列，单独成片 ----
        sb.append(NEWLINE);
        section(sb, batch.unmappedSectionTitle(),
                String.format("附片 %d 行；其中尚未处置 %d 行；本片不含任何口径判定结果",
                        batch.unmappedCount(), batch.unmappedRows().stream().filter(r -> !r.disposed()).count()));
        sb.append(String.join(",", LedgerColumnSpec.unmappedHeaders())).append(NEWLINE);
        for (UnmappedLedgerRow r : batch.unmappedRows()) {
            sb.append(String.join(",", unmappedRow(r))).append(NEWLINE);
        }

        return sb.toString();
    }

    /** 带 BOM 的完整文件内容，供下载端点直接写出。 */
    public static byte[] exportForDownload(LedgerBatch batch) {
        return (UTF8_BOM + export(batch)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void section(StringBuilder sb, String title, String meta) {
        sb.append("# ").append(title).append(NEWLINE);
        sb.append("# ").append(meta).append(NEWLINE);
        sb.append(NEWLINE);
    }

    private static List<String> mappedRow(LedgerRow r) {
        return new ArrayList<>(List.of(
                escape(r.caliberCode()),
                escape(r.caliberName()),
                escape(summarize(r.caliberText())),
                escape(r.effectiveRange()),
                escape(r.viewName()),
                String.valueOf(r.colOrdinal()),
                escape(r.colName()),
                escape(r.sampleFingerprint()),
                String.format("%.2f", r.confidence()),
                escape(r.confirmedBy()),
                r.confirmedAt() == null ? "" : CONFIRMED_AT.format(r.confirmedAt()),
                escape(r.caliberStatus())));
    }

    private static List<String> unmappedRow(UnmappedLedgerRow r) {
        return new ArrayList<>(List.of(
                escape(r.viewName()),
                String.valueOf(r.colOrdinal()),
                escape(r.colName()),
                r.failureCode() == null ? "" : r.failureCode().name(),
                r.failureCode() == null ? "" : escape(r.failureCode().zh()),
                escape(r.nearestText()),
                escape(r.dispositionStatus()),
                escape(r.dispositionBy()),
                r.dispositionAt() == null ? "" : CONFIRMED_AT.format(r.dispositionAt()),
                r.targetCode()));
    }

    /** 口径原文可能很长，导出一份完整对照表不该把整段定义铺开；只取开头。 */
    static String summarize(String caliberText) {
        if (caliberText == null || caliberText.isBlank()) {
            return "";
        }
        String flat = caliberText.strip().replaceAll("\\s+", " ");
        return flat.length() <= 60 ? flat : flat.substring(0, 60) + "…";
    }

    /**
     * 导出件建议文件名：视图名 + 批次号 + 片名。
     *
     * <p>刻意<b>不含导出时刻</b>——带时刻的文件名会让同一批次在磁盘上堆出
     * 「02 次、03 次」而内容完全相同的副本，收件人无法判断哪份才是最新的。
     */
    public static String suggestFileName(LedgerBatch batch) {
        String view = safe(batch.viewName());
        String batchPart = batch.batchNo().isBlank() ? "" : "-" + safe(batch.batchNo());
        return view + batchPart + "-caliber-ledger.csv";
    }

    /** 文件名里只留字母数字与连接符，避免中文路径在部分浏览器下载时编码异常。 */
    private static String safe(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unnamed";
        }
        String cleaned = raw.replaceAll("[^0-9A-Za-z_-]", "_");
        return cleaned.isBlank() ? "unnamed" : cleaned;
    }

    /**
     * 数据行总数（两片之和），供导出件与批次对象互相核对。
     *
     * <p>与 {@link LedgerBatch#dataRowCount()} 应当一致；不一致说明渲染时漏了行或重了行，
     * 是丢列的信号，测试里直接卡这条。
     */
    public static int dataRowCount(LedgerBatch batch) {
        return batch == null ? 0 : batch.dataRowCount();
    }

    /** RFC4180 风格转义：含逗号、引号或换行的字段整体加引号，内部引号翻倍。 */
    static String escape(String raw) {
        if (raw == null) {
            return "";
        }
        boolean needQuote = raw.indexOf(',') >= 0 || raw.indexOf('"') >= 0
                || raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0;
        if (!needQuote) {
            return raw;
        }
        return '"' + raw.replace("\"", "\"\"") + '"';
    }
}
