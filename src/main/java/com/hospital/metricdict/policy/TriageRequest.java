package com.hospital.metricdict.policy;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 分流输入：一列 + 它跑完各路径后的全部候选 + 已发布口径集合。
 *
 * <p>{@code publishedCaliberCodes} 传的是<b>该列已经能落到已发布口径上的那些口径编码</b>，
 * 由调用方从院内字典现状查得。本产品不替调用方猜「哪些口径算已发布」——
 * 已发布与否是院内字典的事实，不是从候选置信度推出来的结论。
 */
public record TriageRequest(
        ExportColumn column,
        List<MatchCandidate> candidates,
        Set<String> publishedCaliberCodes) {

    public TriageRequest {
        if (column == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "分流请求缺少列实体，无法判定 needs-review");
        }
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        publishedCaliberCodes = publishedCaliberCodes == null
                ? Set.of() : Set.copyOf(publishedCaliberCodes);
    }

    public static TriageRequest of(ExportColumn column, List<MatchCandidate> candidates) {
        return new TriageRequest(column, candidates, Set.of());
    }

    /** 最高分候选；无候选时返回 null（调用方须先处理「四条路径均无命中」）。 */
    public MatchCandidate best() {
        MatchCandidate top = null;
        for (MatchCandidate c : candidates) {
            if (top == null || c.confidence() > top.confidence()) {
                top = c;
            }
        }
        return top;
    }

    /**
     * 候选中已发布的口径编码（去重、按首次出现顺序）。
     * 命中 ≥2 条即多口径冲突。
     */
    public Set<String> hitPublishedCalibers() {
        Set<String> out = new LinkedHashSet<>();
        for (MatchCandidate c : candidates) {
            if (publishedCaliberCodes.contains(c.caliberCode())) {
                out.add(c.caliberCode());
            }
        }
        return out;
    }

    public String triple() {
        return column.triple();
    }

    /** 便捷工厂：按路径给一条候选（测试与降级基线用）。 */
    public static MatchCandidate candidate(String caliberCode, MatchPath path, double confidence) {
        return new MatchCandidate(caliberCode, caliberCode, path, confidence,
                path.zh() + " 路径候选，置信度 " + String.format("%.2f", confidence));
    }
}