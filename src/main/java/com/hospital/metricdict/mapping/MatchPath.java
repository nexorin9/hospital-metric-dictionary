package com.hospital.metricdict.mapping;

/**
 * 挂载候选的命中路径。路径本身带基准置信度——
 * 「怎么命中」比「命中了几分」更重要：精确命中和模式命中同样落到 0.9 分，
 * 复核的人需要一眼看出两者分量完全不同，所以路径必须显式带出来。
 *
 * <p>{@link #MODEL} 只在模型路径可用时出现（模型不可达时整条路径不产出候选，
 * 由确定性路径独立承担），本轮确定性实现不产生该路径的候选。
 */
public enum MatchPath {

    /** 归一化后列名与口径名（或口径编码）逐字相等。 */
    EXACT("精确", 0.95),

    /** 归一化后命中别名表。 */
    ALIAS("别名", 0.80),

    /** 字符类型 / 单位 / 时间窗形态一致，且字面重合度过闸。 */
    PATTERN("模式", 0.40),

    /** 院内已发布 ConceptMap 直译命中（只读已发布，草稿不可见）。 */
    CONCEPT_MAP("已发布映射", 0.95),

    /** 模型语义排序（仅模型路径可用时）。 */
    MODEL("模型", 0.0);

    private final String zh;
    private final double baseConfidence;

    MatchPath(String zh, double baseConfidence) {
        this.zh = zh;
        this.baseConfidence = baseConfidence;
    }

    public String zh() {
        return zh;
    }

    /** 基准置信度；PATTERN 的实际置信度由形态证据加减得到，这里只给起点。 */
    public double baseConfidence() {
        return baseConfidence;
    }
}
