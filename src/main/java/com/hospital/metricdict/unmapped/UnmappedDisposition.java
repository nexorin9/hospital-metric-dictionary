package com.hospital.metricdict.unmapped;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.Instant;

/**
 * 一条处置去向：某个挂不上的列最终被领走了没有、领向何处、谁说的、为什么。
 *
 * <p>三种去向在字段自洽上要求不同，这里直接在校验里挡住，不给「不适用却顺手填了个口径编码」
 * 这种日后没法解释的记录留位置：
 * <ul>
 *   <li>{@link DispositionKind#ADD_ALIAS} / {@code CREATE_CALIBER}：口径编码必填；</li>
 *   <li>{@link DispositionKind#MARK_NOT_APPLICABLE}：理由必填，口径编码必须留空。</li>
 * </ul>
 *
 * <p>本记录本身**不**产生映射：处置只是把这一列从清单领走，后续挂载仍走确认流程，
 * 所以这里不保存任何样例值，也不保存置信度。
 */
public record UnmappedDisposition(String columnTriple, String viewName, String colName,
                                  int colOrdinal, DispositionKind kind, String caliberCode,
                                  String operator, String reason, Instant decidedAt) {

    public UnmappedDisposition {
        if (columnTriple == null || columnTriple.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID,
                    "处置去向缺列三元组，拒绝落库");
        }
        if (kind == null) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID,
                    "处置去向缺去向类型，拒绝落库");
        }
        if (operator == null || operator.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID,
                    "处置去向缺经办人，拒绝落库");
        }
        caliberCode = caliberCode == null ? "" : caliberCode.trim();
        reason = reason == null ? "" : reason.trim();
        if (kind.requiresCaliberCode() && caliberCode.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID,
                    "去向 '%s' 必须指明口径编码，未指明时该列仍无处可去", kind.zh());
        }
        if (!kind.requiresCaliberCode() && !caliberCode.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID,
                    "去向 '%s' 判定为无口径意义，不得同时指定口径编码 '%s'", kind.zh(), caliberCode);
        }
        if (kind.requiresReason() && reason.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID,
                    "去向 '%s' 必须填写理由，无理由不予认定无意义", kind.zh());
        }
        if (decidedAt == null) {
            decidedAt = Instant.now();
        }
    }

    /** 三种去向的统一定位入口：列来自清单行，去向与说明由经办人给出。 */
    public static UnmappedDisposition of(UnmappedEntry entry, DispositionKind kind, String caliberCode,
                                         String operator, String reason) {
        if (entry == null) {
            throw new DictionaryException(DictionaryErrorCode.UNMAPPED_DISPOSITION_INVALID,
                    "处置去向缺挂不上的列，拒绝落库");
        }
        return new UnmappedDisposition(entry.triple(), entry.viewName(), entry.colName(),
                entry.colOrdinal(), kind, caliberCode, operator, reason, Instant.now());
    }
}