package com.hospital.metricdict.policy;

/**
 * 一票否决自动放行的三类情形。任一命中即 needs-review，不看置信度多高。
 *
 * <p>三类的共同点：<b>它们否决的不是「像不像」，而是「像了之后会怎样」</b>。
 * 一列以 0.99 挂到某个口径上，如果那个口径本身在依赖环里（重算顺序排不出先后），
 * 或者同一列同时被两条已发布口径认领（挂上去之后两个口径的展开会跟着一起动），
 * 那么它就不是「匹配得准不准」的问题，而是「放行之后谁来解释这个数字」的问题。
 * 置信度再高也只是「字面上更像」，替代不了人在这两种情况下的判断。
 */
public enum TriageReason {

    /** 四类检查全过，可自动放行到待确认队列（仍不等于已发布）。 */
    CLEAR("可自动放行", false),

    /** 置信度低于该路径的阈值档。 */
    BELOW_PATH_THRESHOLD("低于路径阈值", true),

    /** 挂到的口径落在依赖环里，重算顺序无法确定。 */
    IN_DEPENDENCY_CYCLE("环内命中", true),

    /** 同一列命中了多条已发布口径，挂上去会让两条口径的展开同时改动。 */
    MULTI_CALIBER_CONFLICT("多口径冲突", true);

    private final String zh;
    private final boolean needsReview;

    TriageReason(String zh, boolean needsReview) {
        this.zh = zh;
        this.needsReview = needsReview;
    }

    public String zh() {
        return zh;
    }

    /** 是否必须走人工确认。 */
    public boolean needsReview() {
        return needsReview;
    }
}