package com.hospital.metricdict.eval;

import java.util.ArrayList;
import java.util.List;

/**
 * 报告里的一行：同一列在两条路径上的并排结果。
 *
 * <p>逐列对照是这张报告真正有用的地方。汇总命中率只告诉你「整体好不好」，
 * 逐列对照能告诉信息科「哪几列两个路径给的不是一个答案」——那几列正是阈值策略要照顾的对象。
 */
public record EvalRow(
        String triple,
        String viewName,
        String colName,
        String variant,
        String goldCaliberCode,
        ColumnOutcome deterministic,
        ColumnOutcome model) {

    public EvalRow {
        triple = triple == null ? "" : triple;
        viewName = viewName == null ? "" : viewName;
        colName = colName == null ? "" : colName;
        variant = variant == null ? "" : variant;
        goldCaliberCode = goldCaliberCode == null ? "" : goldCaliberCode;
    }

    /** 两条路径给出的口径不一致（含一边挂一边不挂）。这通常是阈值该往哪边动的直接证据。 */
    public boolean divergent() {
        if (deterministic == null || model == null) {
            return false;
        }
        return !deterministic.actualCaliberCode().equals(model.actualCaliberCode());
    }

    /** 报告里给这一行加的标记文本。 */
    public String mark() {
        List<String> tags = new ArrayList<>(2);
        if (model != null && model.degraded()) {
            tags.add("⚠降级");
        }
        if (divergent()) {
            tags.add("⚡两路径不一致");
        }
        return tags.isEmpty() ? "" : String.join(" ", tags);
    }
}