package com.hospital.metricdict.ledger;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 口径对照表里的一行：一列报表列，此刻挂到哪条口径、谁确认的、这条口径现在什么状态。
 *
 * <p>一行<b>只描述已挂载</b>的列。挂不上的列不在这里出现——它们走
 * {@link UnmappedLedgerRow}，在导出件里单独成片。混在一起的下游一定会把
 * 「还没结论」的一行当成「已认可」的映射用下去。
 *
 * <p>不变量：
 * <ul>
 *   <li>口径编码必填，列三元组必填——一行对照表没有口径等于没有对照；</li>
 *   <li>确认人未填时，确认时间必须同样为空，不能出现「有人确认于某时」的半截事实；</li>
 *   <li>口径状态照抄口径自身的业务状态，本行不做推断，也不把「已确认」写成「已发布」。</li>
 * </ul>
 */
public record LedgerRow(String caliberCode,
                        String caliberName,
                        String caliberText,
                        LocalDate effectiveFrom,
                        LocalDate effectiveTo,
                        String viewName,
                        int colOrdinal,
                        String colName,
                        String sampleFingerprint,
                        double confidence,
                        String confirmedBy,
                        Instant confirmedAt,
                        String caliberStatus) {

    public LedgerRow {
        if (caliberCode == null || caliberCode.isBlank()) {
            throw new IllegalArgumentException("对照行缺口径编码，不允许产出无口径的行");
        }
        if (viewName == null || viewName.isBlank() || colName == null || colName.isBlank() || colOrdinal < 1) {
            throw new IllegalArgumentException("对照行缺列三元组：view_name/col_ordinal/col_name 不完整");
        }
        caliberName = caliberName == null ? "" : caliberName;
        caliberText = caliberText == null ? "" : caliberText;
        sampleFingerprint = sampleFingerprint == null ? "" : sampleFingerprint;
        confirmedBy = confirmedBy == null ? "" : confirmedBy;
        caliberStatus = caliberStatus == null ? "" : caliberStatus;
        if (confirmedBy.isBlank() != (confirmedAt == null)) {
            throw new IllegalArgumentException("确认人与确认时间必须同时有无，不能只填一半");
        }
    }

    /** 列实体三元组，与未挂载片同键，两片可按此对齐核对。 */
    public String triple() {
        return viewName + "#" + colOrdinal + "#" + colName;
    }

    /** 是否已有人工确认。没人确认的行在导出件里留空确认人，不假填。 */
    public boolean humanConfirmed() {
        return !confirmedBy.isBlank();
    }

    /** 生效期间的白话写法；长期有效（未设失效日）写「至今」。 */
    public String effectiveRange() {
        String from = effectiveFrom == null ? "未登记" : effectiveFrom.toString();
        String to = effectiveTo == null ? "至今" : effectiveTo.toString();
        return from + " 至 " + to;
    }
}