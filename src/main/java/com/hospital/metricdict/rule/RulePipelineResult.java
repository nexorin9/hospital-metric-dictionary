package com.hospital.metricdict.rule;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.graph.DependencyEdge;

import java.util.List;

/**
 * 一次规则执行的结果：校验结论 + 派生边 + 审计行。
 *
 * <p>「规则没跑起来」与「规则跑过了、没问题」必须能一眼分开：
 * 前者 {@link #errorCode()} 非空且 {@link #blocked()} 为真，后者 {@link #violations()} 为空。
 * 两者都不许用「没报错就算过」糊过去。
 *
 * @param ruleName        规则文件相对路径
 * @param extension       分发到的引擎扩展名
 * @param ruleFingerprint 规则源码 SHA-1
 * @param ruleVersionNote 规则版本说明：扩展名、编译条目数、是否命中编译缓存
 * @param cacheHit        本次执行是否复用了同一指纹的编译产物
 * @param violations      校验违规条目；失败时为一条带错误码的可读说明
 * @param derived         派生边集合（必带规则指纹），可直喂依赖图
 * @param auditEntries    本次写入的规则审计行
 * @param errorCode       缺引擎 / 规则语法错等执行期错误码；无错为 {@code null}
 * @param errorMessage    错误码对应的可读说明；无错为 {@code null}
 */
public record RulePipelineResult(String ruleName,
                                 String extension,
                                 String ruleFingerprint,
                                 String ruleVersionNote,
                                 boolean cacheHit,
                                 List<String> violations,
                                 DerivedEdgeSet derived,
                                 List<RuleAuditEntry> auditEntries,
                                 DictionaryErrorCode errorCode,
                                 String errorMessage) {

    public RulePipelineResult {
        violations = List.copyOf(violations);
        auditEntries = List.copyOf(auditEntries);
    }

    public boolean failed() {
        return errorCode != null;
    }

    /** 本次执行是否阻断口径推进（执行失败，或校验命中违规）。 */
    public boolean blocked() {
        return errorCode != null || !violations.isEmpty();
    }

    public boolean passed() {
        return !blocked();
    }

    public List<DependencyEdge> derivedEdges() {
        return derived == null ? List.of() : derived.edges();
    }

    public int derivedEdgeCount() {
        return derivedEdges().size();
    }
}
