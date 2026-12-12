package com.hospital.metricdict.caliber;

import java.time.Instant;

/**
 * 一条口径状态变更审计。回答「谁、何时、把哪条口径的哪一版、从什么状态改成什么状态、依据什么」。
 *
 * @param auditId      自增序号，回放顺序即写入顺序
 * @param caliberCode  口径编码
 * @param version      变更发生的版本号（回滚时为新生成的版本号）
 * @param action       动作：CONFIRM_PENDING / PUBLISH / RETIRE / ROLLBACK / MODEL_DRAFT
 * @param fromStatus   变更前状态；回滚时为被回滚的归档版本的状态（已废止）
 * @param toStatus     变更后状态
 * @param operator     操作人：人工填工号/姓名，模型路径固定记 model
 * @param operatedAt   变更时间
 * @param basisKind    依据类型：RULE_FINGERPRINT（规则指纹）/ PROMPT_DIGEST（提示摘要指纹）/ MANUAL_NOTE（人工说明）
 * @param basisDigest  依据摘要（指纹本身，不落原文）
 */
public record CaliberAuditEntry(long auditId,
                                String caliberCode,
                                int version,
                                String action,
                                CaliberStatus fromStatus,
                                CaliberStatus toStatus,
                                String operator,
                                Instant operatedAt,
                                String basisKind,
                                String basisDigest) {

    /** 人工确认推进到 已发布。 */
    public static final String ACTION_PUBLISH = "PUBLISH";
    /** 人工确认推进到 已废止。 */
    public static final String ACTION_RETIRE = "RETIRE";
    /** 人工确认推进到 待确认。 */
    public static final String ACTION_CONFIRM_PENDING = "CONFIRM_PENDING";
    /** 回滚：以归档版本为源生成新版本。 */
    public static final String ACTION_ROLLBACK = "ROLLBACK";
    /** 模型输出落 提案/待确认。 */
    public static final String ACTION_MODEL_DRAFT = "MODEL_DRAFT";
    /** 依赖环显式放行（人工豁免）。不改变状态，故 from/to 两栏同为放行前的现行状态。 */
    public static final String ACTION_CYCLE_EXEMPT = "CYCLE_EXEMPT";
    /**
     * 待确认映射被人工退回（退回原因入审计）。
     *
     * <p>退回<b>不改口径状态</b>：待确认 → 提案在状态机里是非法转换，
     * 且退回的是「这一列挂这条口径挂错了」，不是「这条口径本身错了」。
     * 故 from/to 两栏同为退回前的现行状态，退回痕迹只落审计行。
     */
    public static final String ACTION_MAPPING_REJECTED = "MAPPING_REJECTED";

    public boolean fromArchived() {
        return fromStatus != null && fromStatus.isArchived();
    }
}
