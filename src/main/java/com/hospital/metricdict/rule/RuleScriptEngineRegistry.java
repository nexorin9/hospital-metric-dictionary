package com.hospital.metricdict.rule;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 规则引擎注册表：按文件扩展名分发引擎，并按规则源码指纹缓存编译产物。
 *
 * <p>两点沿用参考实现的机制：
 * <ul>
 *   <li>分发前先断言扩展名已注册，未注册直接失败并把已注册引擎列出来，
 *       而不是「找不到就退回默认引擎」——退回会让信息科误以为规则真的跑过了；</li>
 *   <li>编译结果以 {@code 扩展名@SHA-1} 为键缓存，同一指纹只编译一次，
 *       既省重复解析，也让审计里能追到当时跑的是哪一版规则。</li>
 * </ul>
 */
public final class RuleScriptEngineRegistry {

    private final Map<String, RuleScriptEngine> engines = new LinkedHashMap<>();
    private final Map<String, CompiledRule> compiledCache = new TreeMap<>();

    /** 注册引擎；同名扩展名重复注册时保留先注册的那个，避免悄悄换实现。 */
    public RuleScriptEngineRegistry register(RuleScriptEngine engine) {
        engines.putIfAbsent(engine.extension(), engine);
        return this;
    }

    /** 便捷构造：只带默认的行式校验引擎。 */
    public static RuleScriptEngineRegistry withDefaults() {
        return new RuleScriptEngineRegistry().register(new LineRuleEngine());
    }

    public List<String> registeredExtensions() {
        return List.copyOf(engines.keySet());
    }

    /**
     * 取引擎。
     *
     * @throws DictionaryException 扩展名未注册时抛 {@code MISSING_ENGINE}
     */
    public RuleScriptEngine engineFor(String extension) {
        RuleScriptEngine engine = engines.get(extension);
        if (engine == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_ENGINE,
                    "Missing script engine '%s'. 已注册引擎：%s；请把规则文件后缀改成已注册引擎之一，或显式注册新引擎。",
                    extension, engines.keySet());
        }
        return engine;
    }

    /** 编译（带指纹缓存）。语法错误向上抛，由调用方决定是否折成阻断结果。 */
    public CompiledRule compile(RuleSource source, String extension) {
        String key = RuleFingerprint.cacheKey(extension, source.source());
        CompiledRule cached = compiledCache.get(key);
        if (cached != null) {
            return cached;
        }
        CompiledRule compiled = engineFor(extension).compile(source);
        compiledCache.put(key, compiled);
        return compiled;
    }

    public int compiledCacheSize() {
        return compiledCache.size();
    }

    public boolean isCacheHit(RuleSource source, String extension) {
        return compiledCache.containsKey(RuleFingerprint.cacheKey(extension, source.source()));
    }

    /**
     * 跑一遍规则：缺引擎、语法非法、求值违规，一律折成 {@link RuleRunResult} 返回，
     * 绝不静默跳过——「规则没跑起来」和「规则跑过了、没问题」对信息科是两件事。
     */
    public RuleRunResult run(RuleSource source, String extension, Map<String, Object> facts) {
        boolean cacheHit = isCacheHit(source, extension);
        try {
            CompiledRule compiled = compile(source, extension);
            RuleEvaluation evaluation = engineFor(extension).evaluate(compiled, facts);
            return new RuleRunResult(source, compiled, evaluation, cacheHit, null, null);
        } catch (DictionaryException e) {
            return RuleRunResult.failure(source, e.errorCode(), e.getMessage());
        }
    }
}
