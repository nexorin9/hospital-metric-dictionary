package com.hospital.metricdict.impact;

import com.hospital.metricdict.graph.DependencyEdgeType;

import java.util.List;

/**
 * 变更影响清单里的一行：改一条现行口径，会牵动哪一条下游口径、通过哪一类依赖边、依据是什么。
 *
 * <p>一行只描述<b>一条边</b>，不合并多条边到同一终点——同一节点可能同时被登记声明与
 * 派生规则连到（两处依据要各自留痕），也可能从两条不同的上游路径被绕到
 * （改前评审要逐条看清是从哪条路径绕过来的）。
 *
 * @param level          下游层级：{@link #DIRECT} 直接下游、{@link #SECOND} 二级下游
 * @param upstreamCode   本条边的上游口径编码
 * @param caliberCode    受影响口径编码（本条边的下游）
 * @param caliberName    受影响口径名称；未登记口径给占位说明而非空串
 * @param edgeType       边来源分类：登记声明 / 派生规则产出 / 来源不明
 * @param sourceNote     来源说明，登记声明与派生规则分别给出各自的依据原文
 * @param ruleFingerprint 派生规则的源码指纹；非派生边为 {@code ""}
 * @param inCycle        该受影响口径是否处在依赖环里
 * @param cycleCodes     所在环的完整口径清单；{@code inCycle=false} 时为空
 * @param blockConclusion 环内口径的阻断结论（引用发布闸口的同一错误码）；非环内为 {@code ""}
 */
public record ImpactEntry(int level,
                           String upstreamCode,
                           String caliberCode,
                           String caliberName,
                           DependencyEdgeType edgeType,
                           String sourceNote,
                           String ruleFingerprint,
                           boolean inCycle,
                           List<String> cycleCodes,
                           String blockConclusion) {

    /** 直接下游：被这条口径直接登记或直接派生出来的口径。 */
    public static final int DIRECT = 1;
    /** 二级下游：由直接下游再往外一层牵动到的口径。 */
    public static final int SECOND = 2;

    public static final String NAME_UNREGISTERED = "（未登记口径）";

    public ImpactEntry {
        if (level != DIRECT && level != SECOND) {
            throw new IllegalArgumentException("下游层级只能是 1（直接下游）或 2（二级下游），收到：" + level);
        }
        if (edgeType == null) {
            throw new IllegalArgumentException("影响清单行必须带边来源分类，不允许留空");
        }
        cycleCodes = cycleCodes == null ? List.of() : List.copyOf(cycleCodes);
        ruleFingerprint = ruleFingerprint == null ? "" : ruleFingerprint;
        sourceNote = sourceNote == null ? "" : sourceNote;
        blockConclusion = blockConclusion == null ? "" : blockConclusion;
    }

    public boolean isDirect() {
        return level == DIRECT;
    }

    public boolean isSecondLevel() {
        return level == SECOND;
    }

    public boolean isDeclared() {
        return edgeType == DependencyEdgeType.DECLARED;
    }

    public boolean isDerived() {
        return edgeType == DependencyEdgeType.DERIVED;
    }

    /** 层级的中文说法，直接进表格与界面表头。 */
    public String levelLabel() {
        return isDirect() ? "直接下游" : "二级下游";
    }

    /** 环内口径清单的展示文本；不在环里返回 {@code ""}。 */
    public String cycleText() {
        return cycleCodes.isEmpty() ? "" : String.join(" → ", cycleCodes);
    }
}
