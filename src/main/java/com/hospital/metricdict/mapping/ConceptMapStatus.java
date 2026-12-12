package com.hospital.metricdict.mapping;

/**
 * ConceptMap（跨系统字段对照制品）的发布状态。
 *
 * <p>与口径状态同构但独立：口径的待确认/已发布说的是「指标定义有没有定」，
 * ConceptMap 的说的是「两个系统的字段对照关系有没有定」。两者的生命周期各自独立推进，
 * 但都遵守同一条硬规矩：<b>只有已发布的对照关系可以被查</b>。
 */
public enum ConceptMapStatus {

    /** 草稿：刚由规则派生或模型建议生成，还没有人看过 */
    DRAFT("草稿"),

    /** 待确认：人工复核中，未确认前不可被匹配查询读到 */
    PENDING_CONFIRM("待确认"),

    /** 已发布：确认写回院内主数据后，跨系统匹配唯一可读的状态 */
    PUBLISHED("已发布");

    private final String zh;

    ConceptMapStatus(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /** 是否可被跨系统匹配读取。只有已发布为真。 */
    public boolean readableByMatch() {
        return this == PUBLISHED;
    }
}
