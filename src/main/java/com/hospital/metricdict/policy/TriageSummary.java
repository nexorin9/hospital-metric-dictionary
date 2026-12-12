package com.hospital.metricdict.policy;

import com.hospital.metricdict.mapping.MatchPath;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * 分流汇总：批内 needs-review 与自动放行的条数，以及按路径的分布。
 * 界面上「本批 N 列，待复核 M 列」那一行读的就是它。
 */
public record TriageSummary(
        int total,
        int needsReview,
        int autoPass,
        Map<MatchPath, Integer> byPath) {

    public TriageSummary {
        byPath = byPath == null
                ? Map.of()
                : Collections.unmodifiableMap(new EnumMap<>(byPath));
    }

    public int countOf(MatchPath path) {
        Integer v = byPath.get(path);
        return v == null ? 0 : v;
    }

    public String oneLine() {
        return "本批 " + total + " 列，待复核 " + needsReview + " 列，可自动放行 " + autoPass + " 列";
    }
}