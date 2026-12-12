package com.hospital.metricdict.ledger;

import com.hospital.metricdict.mapping.UnmappedReason;
import com.hospital.metricdict.unmapped.MatchFailureCode;

import java.time.Instant;

/**
 * 对照表导出件里<b>第二片</b>的一行：一列还没挂上口径的列，以及它接下来被怎么处置了。
 *
 * <p>与 {@link LedgerRow} 并列成片，标题与表头都不同，文件里不会互相盖住。
 * 本行<b>永远不带口径结论</b>：最近候选只作参考列，目标口径列恒空——
 * 要给这一列口径，得先走确认流程或处置流程留下审计，不由本行代劳。
 *
 * <p>「处置状态」这一列是本片相对已有清单的增量：清单导出只说明「挂不上」，
 * 不说明「科室后来拿它怎么办了」。补上这一列之后，导出的对照表才真正对得上账——
 * 评审时问「这列现在归谁管」，看这一列即可，不必再去翻另一份处置台账。
 */
public record UnmappedLedgerRow(String viewName,
                                int colOrdinal,
                                String colName,
                                MatchFailureCode failureCode,
                                UnmappedReason reason,
                                String nearestCaliberCode,
                                double nearestConfidence,
                                String dispositionStatus,
                                String dispositionBy,
                                Instant dispositionAt) {

    /** 还没人处置时的说法。它不是「无结论」，是「结论还没做」。 */
    public static final String DISPOSITION_PENDING = "尚未处置（等科室定去向）";

    /** 被认定在本视图里无口径意义（如备注列、序号列）的说法。 */
    public static final String DISPOSITION_NOT_APPLICABLE = "已认定本视图内无口径意义";

    public UnmappedLedgerRow {
        if (viewName == null || viewName.isBlank() || colName == null || colName.isBlank() || colOrdinal < 1) {
            throw new IllegalArgumentException("未挂载行缺列三元组");
        }
        nearestCaliberCode = nearestCaliberCode == null ? "" : nearestCaliberCode;
        dispositionStatus = dispositionStatus == null ? "" : dispositionStatus;
        dispositionBy = dispositionBy == null ? "" : dispositionBy;
    }

    public static UnmappedLedgerRow pendingDisposition(String viewName, int colOrdinal, String colName,
                                                       MatchFailureCode failureCode, UnmappedReason reason,
                                                       String nearestCaliberCode, double nearestConfidence) {
        return new UnmappedLedgerRow(viewName, colOrdinal, colName, failureCode, reason,
                nearestCaliberCode, nearestConfidence, DISPOSITION_PENDING, "", null);
    }

    /** 列实体三元组，与已挂载片同键。 */
    public String triple() {
        return viewName + "#" + colOrdinal + "#" + colName;
    }

    /** 本行是否已有处置结论。 */
    public boolean disposed() {
        return !DISPOSITION_PENDING.equals(dispositionStatus);
    }

    /** 最近候选的人话写法；没有候选时写「无候选」。它不是挂载结果。 */
    public String nearestText() {
        if (nearestCaliberCode.isBlank()) {
            return "无候选";
        }
        return String.format("%s（%.2f，仅参考）", nearestCaliberCode, nearestConfidence);
    }

    /**
     * 本行恒不带目标口径。
     *
     * <p>刻意做成无参方法：调用方没有位置把口径编码塞进来，清单与未挂载片
     * 就不可能因为「顺手」而长出一条映射。
     */
    public String targetCode() {
        return "";
    }
}