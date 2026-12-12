package com.hospital.metricdict.model;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

/**
 * 送给模型的候选口径摘要——只带编码与名称两个字段。
 *
 * <p>刻意不把口径的表达式、证据链、派生规则一并外发：模型这一路径只负责
 * 「在已经筛出来的候选集里排个先后、说句人话」，它不需要知道口径是怎么算出来的。
 * 少发一份东西，就少一份院内口径外流的口子。
 */
public record CaliberBrief(String caliberCode, String caliberName) {

    public CaliberBrief {
        if (caliberCode == null || caliberCode.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "候选口径摘要缺少 caliber_code，不允许把无归属口径送进模型候选集");
        }
        caliberName = caliberName == null ? "" : caliberName;
    }
}