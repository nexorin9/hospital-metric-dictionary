package com.hospital.metricdict.rule;

import java.util.Map;

/**
 * 校验/派生规则引擎。
 *
 * <p>按扩展名注册到 {@link RuleScriptEngineRegistry}；一个扩展名一个引擎，
 * 编译与求值由引擎自己实现，业务层只认扩展名，不认具体引擎类型。
 */
public interface RuleScriptEngine {

    /** 本引擎负责的扩展名，如 {@code linecheck}。 */
    String extension();

    /**
     * 编译规则源码。
     *
     * @throws com.hospital.metricdict.error.DictionaryException 语法非法时抛
     *         {@code RULE_SYNTAX_ERROR}，并带行号与规则文件名
     */
    CompiledRule compile(RuleSource source);

    /** 对一组事实求值，返回是否阻断发布与逐条违规说明。 */
    RuleEvaluation evaluate(CompiledRule compiled, Map<String, Object> facts);
}