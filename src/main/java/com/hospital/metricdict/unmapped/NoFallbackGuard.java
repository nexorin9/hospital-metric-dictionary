package com.hospital.metricdict.unmapped;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.ColumnMatchResult;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.policy.PathThresholdPolicy;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 「禁止兜底归类」的强制断言点。
 *
 * <p>整套挂载逻辑最危险的一种失败不是报错，而是安静地给出一个勉强的结果：
 * 模式路径跑到 0.42、阈值 0.55，代码里顺手把最近邻返回了。对账时没人看得出这一列
 * 其实是猜的，等到指标对不上再回头查，已经晚了几个月。
 *
 * <p>因此把这条约束从「约定」变成「构造不出来」：
 * <ul>
 *   <li>{@link #targetCodeFor} 只返回过了所属路径阈值的口径，一条都没过就返回空串，
 *       哪怕最近邻就摆在列表第一位；</li>
 *   <li>两条以上口径并列最高分时同样返回空串——机器不替人择一；</li>
 *   <li>{@link #assertNoBelowThresholdFallback} 在结果落库/出界面之前扫一遍，
 *       只要有列是低于阈值被挂上去的，直接抛 {@link DictionaryErrorCode#FALLBACK_BELOW_THRESHOLD}，
 *       宁可整轮失败，也不放一个假映射过去。</li>
 * </ul>
 */
public final class NoFallbackGuard {

    /** 并列判定容差，与匹配引擎、清单归集保持一致。 */
    static final double EPS = 1e-9;

    private NoFallbackGuard() {
    }

    /**
     * 本列能否给出目标口径：只有过阈值且唯一时才能给，其余一律空串。
     *
     * <p>注意本方法刻意**不看**「有没有候选」——有候选但没过阈值时返回空串，
     * 这正是本轮要强制的行为。
     *
     * @return 口径编码，或空串（不得返回 null）
     */
    public static String targetCodeFor(List<MatchCandidate> candidates, PathThresholdPolicy policy) {
        if (candidates == null || candidates.isEmpty() || policy == null) {
            return "";
        }
        Set<String> passed = new LinkedHashSet<>();
        for (MatchCandidate c : candidates) {
            if (c == null) {
                continue;
            }
            double threshold = policy.thresholdFor(c.path());
            if (c.confidence() + EPS >= threshold) {
                passed.add(c.caliberCode());
            }
        }
        // 过阈值的口径有两条以上 → 并列最高分，机器不择一
        return passed.size() == 1 ? passed.iterator().next() : "";
    }

    /**
     * 结果级断言：已挂载列的最佳候选必须过它所属路径的阈值。
     *
     * <p>低于阈值却仍挂上了目标口径，等同于把猜测当成院内认可的映射，直接失败。
     *
     * @throws DictionaryException FALLBACK_BELOW_THRESHOLD
     */
    public static void assertNoBelowThresholdFallback(MatchReport report, PathThresholdPolicy policy) {
        if (report == null || policy == null) {
            return;
        }
        for (ColumnMatchResult matched : report.matched()) {
            MatchCandidate best = matched.best();
            if (best == null) {
                continue;
            }
            double threshold = policy.thresholdFor(best.path());
            if (best.confidence() + EPS < threshold) {
                throw new DictionaryException(DictionaryErrorCode.FALLBACK_BELOW_THRESHOLD,
                        "列 '%s' 由%s路径以 %.2f 挂载口径 '%s'，低于该路径阈值 %.2f，已阻断整轮结果",
                        matched.triple(), best.path().zh(), best.confidence(), best.caliberCode(), threshold);
            }
        }
    }

    /**
     * 清单级断言：清单行必须全部没有目标口径。
     *
     * @throws DictionaryException FALLBACK_BELOW_THRESHOLD
     */
    public static void assertListCarriesNoTargetCode(UnmappedList list) {
        if (list == null) {
            return;
        }
        for (UnmappedEntry e : list.entries()) {
            if (!e.targetCode().isEmpty()) {
                throw new DictionaryException(DictionaryErrorCode.FALLBACK_BELOW_THRESHOLD,
                        "挂不上的列 '%s' 在清单中带出目标口径，已阻断导出", e.triple());
            }
        }
    }
}