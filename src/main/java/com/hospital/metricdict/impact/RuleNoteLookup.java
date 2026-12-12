package com.hospital.metricdict.impact;

import com.hospital.metricdict.rule.DerivedEdgeSet;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规则指纹 → 规则说明的查法。
 *
 * <p>派生边在依赖图里只留一个源码指纹（{@link com.hospital.metricdict.graph.DependencyEdge#basisDigest()}），
 * 指纹本身对人不可读。影响清单要给人看，所以这里补一层查表：把指纹还原成
 * 「规则文件名 + 指纹」，评审的人才知道这条派生依赖出自哪一版规则。
 *
 * <p>查不到时返回 {@code null}，调用方退回「未登记规则文件名」的兜底说法——
 * 不因为查不到说明就把这条派生边从清单里抹掉：边是真的，只是说明暂时补不齐。
 */
@FunctionalInterface
public interface RuleNoteLookup {

    /** 按规则指纹取规则说明；查不到返回 {@code null}。 */
    String describe(String ruleFingerprint);

    /** 无规则名可查时使用：指纹本身即全部依据。 */
    static RuleNoteLookup none() {
        return fingerprint -> null;
    }

    /** 由本轮跑过的派生边集合建表：规则指纹 → 规则文件名。 */
    static RuleNoteLookup ofRuleSets(List<DerivedEdgeSet> ruleSets) {
        Map<String, String> byFingerprint = new LinkedHashMap<>();
        if (ruleSets != null) {
            for (DerivedEdgeSet set : ruleSets) {
                byFingerprint.putIfAbsent(set.ruleFingerprint(), set.ruleName());
            }
        }
        return fingerprint -> fingerprint == null ? null : byFingerprint.get(fingerprint);
    }
}
