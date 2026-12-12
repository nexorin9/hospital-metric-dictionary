package com.hospital.metricdict.caliber;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.LocalDate;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 口径实体入库校验器。口径只认院内字典制品，缺一字段即拒绝入库——
 * 少一个 caliber_code 或 caliber_text 的口径制品一旦进了字典，
 * 后续展开与对照都会静默给出错误结果，因此这里一律显式失败。
 */
public final class CaliberValidator {

    /** 口径编码：字母数字与 - _ .，长度 3..64，院内字典制品的稳定标识。 */
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{2,63}$");

    /** 口径原文长度上限，超长视为非法制品（避免把整张报表塞进口径定义）。 */
    private static final int MAX_TEXT_LENGTH = 20_000;

    public void validate(Caliber c) {
        if (c == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD, "口径实体为 null，缺少 caliber_code/caliber_name/caliber_text 等必填字段");
        }
        requireText(c.caliberCode(), "caliber_code");
        requireText(c.caliberName(), "caliber_name");
        requireText(c.caliberText(), "caliber_text");

        if (!CODE_PATTERN.matcher(c.caliberCode()).matches()) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "caliber_code 非法：'%s'，只允许字母数字与 - _ . 且长度 3..64", c.caliberCode());
        }
        if (c.version() < 1) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "version 非法：%d，版本号必须从 1 开始递增", c.version());
        }
        if (c.status() == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD, "缺少必填字段 status（提案/待确认/已发布/已废止）");
        }
        if (c.effectiveFrom() == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD, "缺少必填字段 effective_from（口径生效起日）");
        }
        if (c.effectiveTo() != null && c.effectiveTo().isBefore(c.effectiveFrom())) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "生效期间非法：effective_to(%s) 早于 effective_from(%s)", c.effectiveTo(), c.effectiveFrom());
        }
        if (c.prevVersion() != null && c.prevVersion() >= c.version()) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "prev_version(%d) 非法：必须指向更早的版本", c.prevVersion());
        }
        if (c.caliberText().length() > MAX_TEXT_LENGTH) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "caliber_text 超长：%d 字符，上限 %d", c.caliberText().length(), MAX_TEXT_LENGTH);
        }
        if (c.parentCode() != null && c.parentCode().equals(c.caliberCode())) {
            throw new DictionaryException(DictionaryErrorCode.PARENT_CYCLE,
                    "口径 '%s' 的 parent_code 指向自身", c.caliberCode());
        }
        for (String down : c.declaredDownstream()) {
            if (down == null || down.isBlank()) {
                throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                        "declared_downstream 含空项：口径 '%s' 登记的下游编码不得为空", c.caliberCode());
            }
        }
    }

    private void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "缺少必填字段 %s，口径制品不完整，拒绝入库", field);
        }
    }

    /** 展开候选集只认现行与在途版本，已废止版本可读但不参与候选。 */
    public List<Caliber> filterExpansionCandidates(List<Caliber> all) {
        return all.stream().filter(c -> !c.isArchived()).toList();
    }

    /** 便捷断言：生效期间是否覆盖给定日期（effective_to 为空表示现行未到期）。 */
    public static boolean coversPeriod(Caliber c, LocalDate day) {
        if (c.effectiveFrom() == null || day.isBefore(c.effectiveFrom())) {
            return false;
        }
        return c.effectiveTo() == null || !day.isAfter(c.effectiveTo());
    }
}