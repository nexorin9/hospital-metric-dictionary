package com.hospital.metricdict.rule;

import java.time.Instant;

/**
 * 一条规则执行审计。回答「什么时候、按哪一版规则、跑了什么、得出什么结论、连出了哪些派生边」。
 *
 * <p>口径状态审计（{@code caliber_audit}）记的是「口径被谁推进到哪一步」，
 * 本表记的是「推进那一步时，规则本身是不是换过版本」。两张表互补：
 * 只看口径审计，看不出当时依据的规则源码后来被改过。
 *
 * @param auditId         自增序号，回放顺序即写入顺序
 * @param ruleName        规则文件相对路径
 * @param extension       分发到的引擎扩展名
 * @param ruleFingerprint 规则源码 SHA-1（完整 40 位十六进制，便于与规则库里的文件逐字核对）
 * @param ruleVersionNote 规则版本说明：扩展名、编译条目数、是否命中编译缓存
 * @param action          VALIDATE（校验结论）/ DERIVE（派生边产出）
 * @param caliberCode     本次针对的口径编码；整规则级结论记 {@code *}（取不到上下文时）
 * @param conclusion      可读结论：违规条目、错误码，或「产出 N 条派生边」的说明
 * @param operator        执行发起人（模型路径固定记 model）
 * @param operatedAt      执行时间
 */
public record RuleAuditEntry(long auditId,
                             String ruleName,
                             String extension,
                             String ruleFingerprint,
                             String ruleVersionNote,
                             String action,
                             String caliberCode,
                             String conclusion,
                             String operator,
                             Instant operatedAt) {

    /** 写下一条校验结论。 */
    public static final String ACTION_VALIDATE = "VALIDATE";
    /** 写下一条派生边产出。 */
    public static final String ACTION_DERIVE = "DERIVE";

    /** 规则级（不针对单条口径）的结论记在 {@code *} 下。 */
    public static final String RULE_LEVEL = "*";

    public boolean isDerivation() {
        return ACTION_DERIVE.equals(action);
    }
}
