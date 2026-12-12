package com.hospital.metricdict.unmapped;

/**
 * 挂不上列的原因码：一条清单行要说清「哪条路径试了、卡在哪一步」。
 *
 * <p>为什么单独有一套码：科室收到「这列挂不上」之后要能分头处理——
 * {@link #NO_CANDIDATE} 要补表头或补别名，{@link #BELOW_PATH_THRESHOLD} 要复核阈值，
 * {@link #TOP_TIE} 要人来择一，{@link #UPSTREAM_UNDECIDED} 要等对端恢复。
 * 一律写成「挂不上」等于把这四类活又退回给信息科猜。
 *
 * <p>码本身是稳定的机器可读标识，中文说明随 {@link #zh()} 走，不写进数据行。
 */
public enum MatchFailureCode {

    /** 该路径一条候选都没产出（字典里根本没有同名/同义口径）。 */
    NO_CANDIDATE("该路径未产出任何候选"),
    /** 产出候选了，但最高分没过本路径阈值——这就是禁止兜底的那一列。 */
    BELOW_PATH_THRESHOLD("命中但低于该路径置信度阈值"),
    /** 两条以上口径并列最高分，机器不许替人择一。 */
    TOP_TIE("多条口径并列最高分"),
    /** 对端术语服务/模型不可用，本列没判定过，不等于「没有口径」。 */
    UPSTREAM_UNDECIDED("对端未返回结果，本列未判定"),
    /** 候选命中的口径落在依赖环里，本轮不许据此推进。 */
    CYCLE_VETO("候选口径处于依赖环内"),
    /** 同一列同时命中多条已发布口径且互相冲突，须人工择一。 */
    MULTI_CALIBER_CONFLICT("同时命中多条已发布口径且互相冲突");

    private final String zh;

    MatchFailureCode(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /** 该原因是否意味着「这条列本轮没有口径」，需要补数据或补别名后才能继续。 */
    public boolean needsDataFix() {
        return this == NO_CANDIDATE || this == BELOW_PATH_THRESHOLD;
    }

    /** 该原因是否意味着「结果没判定」，必须等对端恢复后重跑，不得当成无映射。 */
    public boolean undecided() {
        return this == UPSTREAM_UNDECIDED;
    }
}