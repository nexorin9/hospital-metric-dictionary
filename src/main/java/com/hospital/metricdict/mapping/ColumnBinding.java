package com.hospital.metricdict.mapping;

import java.time.Instant;

/**
 * 一条列 → 口径的挂载记录。
 *
 * <p>{@code boundFingerprint} 是挂载那一刻该列的样例值指纹快照，
 * 不是列当前指纹的下拉视图：它回答的是「这条映射当初是在什么形态下被人确认的」。
 * 下次挂载时拿它和当前批次算出的指纹比对，对不上就是形态变了，
 * 旧映射必须停下来等人重新确认——这是字段对照可信度的地基。
 */
public record ColumnBinding(
        String viewName,
        int colOrdinal,
        String colName,
        String caliberCode,
        String boundFingerprint,
        String batchNo,
        Instant boundAt) {

    public String triple() {
        return viewName + "#" + colOrdinal + "#" + colName;
    }
}