package com.hospital.metricdict.model;

import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;

import java.util.List;

/**
 * 模型给出的排序结果。
 *
 * <p>这里所有候选的 {@link MatchPath} 一律是 {@link MatchPath#MODEL}，置信度一律低于 1：
 * 模型说它最像谁，只能进「待确认」等人工看，不能自己把口径挂上去。
 * 这一条由业务层的状态机兜底（{@code NON_HUMAN_TRANSITION_REJECTED}），
 * 网关这一层则保证它连「高置信度」都伪装不出来——伪造一个 0.99 出来也没用。
 */
public record ModelRanking(List<MatchCandidate> ranked, String explanation, ModelCallMeta meta) {

    /** 模型路径的置信度上限：低于任一确定性路径的 EXACT，稍高于 PATTERN。 */
    public static final double MODEL_CONFIDENCE_CAP = 0.70;

    public ModelRanking {
        ranked = ranked == null ? List.of() : List.copyOf(ranked);
        explanation = explanation == null ? "" : explanation;
    }

    public boolean empty() {
        return ranked.isEmpty();
    }

    /** 排第一的候选；空排序返回 null（此时由确定性路径独立承担）。 */
    public MatchCandidate best() {
        return ranked.isEmpty() ? null : ranked.get(0);
    }

    public double confidence() {
        MatchCandidate b = best();
        return b == null ? 0.0 : b.confidence();
    }

    /**
     * 把模型给的置信度压到 {@link #MODEL_CONFIDENCE_CAP} 以内。
     * 越界说明模型对自己的判断不诚实，宁可低报也不让它盖过确定性路径。
     */
    public double cappedConfidence() {
        return Math.min(confidence(), MODEL_CONFIDENCE_CAP);
    }

    public MatchPath path() {
        return MatchPath.MODEL;
    }
}