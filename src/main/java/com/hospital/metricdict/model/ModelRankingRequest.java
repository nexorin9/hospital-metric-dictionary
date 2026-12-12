package com.hospital.metricdict.model;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.DeidentificationGuard;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 单列的模型排序请求。入参只有三样：列的三元组定位、样例值的形态摘要、候选口径集。
 *
 * <p>三条边界写死在这里，理由都不是「规范要求」：
 * <ol>
 *   <li><b>候选集外的东西一律不发</b>——模型只在已筛出的候选里排序，
 *       不允许它提一个字典里根本没有的口径。这条同时是防幻觉的第一道闸。</li>
 *   <li><b>只发形态摘要不发整表</b>——送 {@code 费用金额}、{@code 1234.56} 这类形态就够模型判断语义了；
 *       把整张报表推给院外部点是另一种性质的事，本产品不做。</li>
 *   <li><b>样例值先过脱敏守卫</b>——构造时调 {@link DeidentificationGuard#guardColumn}，
 *       命中疑似身份证/手机号直接拒绝构造，根本到不了 HTTP 层。</li>
 * </ol>
 */
public record ModelRankingRequest(
        String viewName,
        int colOrdinal,
        String colName,
        List<String> sampleValues,
        List<CaliberBrief> candidates) {

    /** 单列外发的样例形态上限：够看出是金额还是枚举就行，多了没有信息增益。 */
    public static final int SAMPLE_SUMMARY_LIMIT = 5;

    /** 候选集上限：候选集本身已由确定性路径筛过，再大说明上游筛漏了。 */
    public static final int CANDIDATE_LIMIT = 50;

    public ModelRankingRequest {
        if (viewName == null || viewName.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "模型排序请求缺少 view_name，列定位三元组不完整");
        }
        if (colName == null || colName.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "模型排序请求的视图 '%s' 缺少 col_name，列定位三元组不完整", viewName);
        }
        if (colOrdinal < 1) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "视图 '%s' 列 '%s' 的 col_ordinal 非法：%d，列序号从 1 开始", viewName, colName, colOrdinal);
        }
        sampleValues = sampleValues == null ? List.of() : List.copyOf(sampleValues);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        if (candidates.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.MODEL_SCHEMA_INVALID,
                    "视图 '%s' 列 '%s' 的候选口径集为空：模型只做候选集内排序，空集不构成可排序请求",
                    viewName, colName);
        }
        if (candidates.size() > CANDIDATE_LIMIT) {
            throw new DictionaryException(DictionaryErrorCode.SAMPLE_LIMIT_EXCEEDED,
                    "视图 '%s' 列 '%s' 的候选口径 %d 条，超出单次外发上限 %d 条；请先在确定性路径收敛候选集",
                    viewName, colName, candidates.size(), CANDIDATE_LIMIT);
        }
        // 脱敏守卫在构造期就拦，不给「先建对象、后调 HTTP」留口子。
        DeidentificationGuard.guardColumn(viewName, colName, sampleValues);
    }

    public String triple() {
        return viewName + "#" + colOrdinal + "#" + colName;
    }

    /** 去重后的样例形态摘要，最多 {@link #SAMPLE_SUMMARY_LIMIT} 条。 */
    public List<String> sampleSummary() {
        LinkedHashSet<String> unique = new LinkedHashSet<>(sampleValues);
        List<String> out = new ArrayList<>(Math.min(unique.size(), SAMPLE_SUMMARY_LIMIT));
        for (String v : unique) {
            if (out.size() == SAMPLE_SUMMARY_LIMIT) {
                break;
            }
            out.add(v);
        }
        return out;
    }

    /** 候选集里的口径编码，用于校验模型返回的排序没有越界。 */
    public List<String> candidateCodes() {
        return candidates.stream().map(CaliberBrief::caliberCode).toList();
    }

    public boolean containsCaliber(String code) {
        return candidates.stream().anyMatch(c -> c.caliberCode().equals(code));
    }
}