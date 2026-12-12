package com.hospital.metricdict.caliber;

/**
 * 口径业务状态。状态迁移规则由 Task 5 的状态机单独负责，
 * 本轮只固化取值，供仓储层持久化与后续状态机复用。
 */
public enum CaliberStatus {

    /** 提案：新建或由规则派生的口径草稿 */
    PROPOSED("提案"),

    /** 待确认：人工确认前、模型输出落点 */
    PENDING_CONFIRM("待确认"),

    /** 已发布：写回院内主数据成功后 */
    PUBLISHED("已发布"),

    /** 已废止：归档历史版本，不参与展开候选集 */
    RETIRED("已废止");

    private final String zh;

    CaliberStatus(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    public boolean isArchived() {
        return this == RETIRED;
    }
}