package com.hospital.metricdict.rule;

import java.util.List;

/**
 * 规则求值结果。
 *
 * @param violations 违规说明，逐条可读；空列表表示通过
 * @param blocked    是否阻断发布：任一违规即阻断，不做「警告后放行」
 */
public record RuleEvaluation(List<String> violations, boolean blocked) {

    public RuleEvaluation {
        violations = List.copyOf(violations);
    }

    public static RuleEvaluation passed() {
        return new RuleEvaluation(List.of(), false);
    }
}