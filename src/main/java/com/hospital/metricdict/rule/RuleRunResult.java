package com.hospital.metricdict.rule;

import com.hospital.metricdict.error.DictionaryErrorCode;

import java.util.List;

/**
 * 一次规则运行的可核对结果。
 *
 * <p>把「编译失败 / 语法错误」也折进同一个结果类型，是为了让调用方不必区分
 * 「抛异常」和「返回违规」两套处理：只要 {@link #blocked()} 为真，字典就不得放行。
 *
 * @param source      规则来源
 * @param compiled    编译产物；引擎缺失或语法错误时为 {@code null}
 * @param evaluation  求值结果；未进入求值阶段时为 {@code null}
 * @param cacheHit    编译产物是否命中指纹缓存
 * @param errorCode   失败时的错误码；无失败为 {@code null}
 * @param errorMessage 失败时的可读说明；无失败为 {@code null}
 */
public record RuleRunResult(
        RuleSource source,
        CompiledRule compiled,
        RuleEvaluation evaluation,
        boolean cacheHit,
        DictionaryErrorCode errorCode,
        String errorMessage) {

    /** 阻断分两类：规则命中违规，或规则本身跑不起来。 */
    public boolean blocked() {
        return errorCode != null || evaluation == null || evaluation.blocked();
    }

    /** 逐条可读原因；编译/分发失败时给一条错误说明，违规时给违规清单。 */
    public List<String> violations() {
        if (errorCode != null) {
            return List.of(errorCode.name() + "：" + errorMessage);
        }
        return evaluation == null ? List.of() : evaluation.violations();
    }

    public static RuleRunResult failure(RuleSource source, DictionaryErrorCode code, String message) {
        return new RuleRunResult(source, null, null, false, code, message);
    }
}
