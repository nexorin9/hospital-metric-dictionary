package com.hospital.metricdict.rule;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 引擎分发与编译缓存的对照用例。
 *
 * <p>对照 {@code github_ref} 参考实现的两点：扩展名未注册时按
 * {@code checkArgument(engines.containsKey(extension), "Missing script engine '%s'.", extension)}
 * 的方式显式失败；编译产物以「扩展名@SHA-1」为键缓存复用。
 */
class RuleScriptEngineRegistryTest {

    private static final RuleSource RULES = new RuleSource(
            "sample-data/calibers.rules.linecheck",
            """
            # 口径发布前校验
            REQUIRE caliber_code NOT_BLANK
            REQUIRE caliber_text NOT_BLANK
            REQUIRE caliber_text NOT_CONTAINS 待定
            REJECT   status        EQUALS RETIRED
            """);

    @Test
    @DisplayName("缺引擎：按扩展名取不到引擎时显式报错，并把已注册引擎一并列出")
    void missingEngineFailsLoudly() {
        RuleScriptEngineRegistry registry = RuleScriptEngineRegistry.withDefaults();

        DictionaryException e = assertThrows(DictionaryException.class, () -> registry.engineFor("derive"));
        assertEquals(DictionaryErrorCode.MISSING_ENGINE, e.errorCode());
        assertTrue(e.getMessage().contains("Missing script engine 'derive'."), "实际：" + e.getMessage());
        assertTrue(e.getMessage().contains("linecheck"), "报错应列出已注册引擎，实际：" + e.getMessage());

        assertEquals(DictionaryErrorCode.MISSING_ENGINE, assertThrows(DictionaryException.class,
                () -> registry.compile(RULES, "derive")).errorCode());
    }

    @Test
    @DisplayName("重复注册同名扩展名保留先注册的那个，不悄悄换实现")
    void duplicateRegistrationKeepsFirst() {
        RuleScriptEngineRegistry registry = RuleScriptEngineRegistry.withDefaults();
        RuleScriptEngine custom = new RuleScriptEngine() {
            @Override
            public String extension() {
                return LineRuleEngine.EXTENSION;
            }

            @Override
            public CompiledRule compile(RuleSource source) {
                throw new DictionaryException(DictionaryErrorCode.RULE_SYNTAX_ERROR, "不应被调用");
            }

            @Override
            public RuleEvaluation evaluate(CompiledRule compiled, Map<String, Object> facts) {
                throw new DictionaryException(DictionaryErrorCode.RULE_SYNTAX_ERROR, "不应被调用");
            }
        };
        registry.register(custom);

        assertEquals(List.of("linecheck"), registry.registeredExtensions());
        assertTrue(registry.engineFor("linecheck") instanceof LineRuleEngine);
    }

    @Test
    @DisplayName("编译缓存：同一源码指纹只编译一次，改一行则指纹改变")
    void compileCacheReusesByFingerprint() {
        RuleScriptEngineRegistry registry = RuleScriptEngineRegistry.withDefaults();

        assertFalse(registry.isCacheHit(RULES, LineRuleEngine.EXTENSION), "首次编译前不应命中缓存");
        CompiledRule first = registry.compile(RULES, LineRuleEngine.EXTENSION);
        assertEquals(1, registry.compiledCacheSize());

        assertTrue(registry.isCacheHit(RULES, LineRuleEngine.EXTENSION), "同指纹应命中缓存");
        CompiledRule second = registry.compile(RULES, LineRuleEngine.EXTENSION);
        assertEquals(1, registry.compiledCacheSize(), "命中缓存时不应重复编译");
        assertEquals(first.fingerprint(), second.fingerprint());

        RuleSource edited = new RuleSource(RULES.name(), RULES.source() + "REQUIRE caliber_name NOT_CONTAINS 内部\n");
        CompiledRule third = registry.compile(edited, LineRuleEngine.EXTENSION);
        assertNotEquals(first.fingerprint(), third.fingerprint(), "源码改动后指纹必须变化");
        assertEquals(2, registry.compiledCacheSize());
        assertEquals(5, third.statements().size(), "编辑后的规则应多出一条");
    }

    @Test
    @DisplayName("规则语法错：报错带文件名与行号，指纹为源码 SHA-1")
    void syntaxErrorCarriesLineNumber() {
        RuleSource bad = new RuleSource("rules/broken.rules.linecheck",
                "REQUIRE caliber_code NOT_BLANK\nWISHH caliber_text NOT_BLANK\n");

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> RuleScriptEngineRegistry.withDefaults().compile(bad, LineRuleEngine.EXTENSION));
        assertEquals(DictionaryErrorCode.RULE_SYNTAX_ERROR, e.errorCode());
        assertTrue(e.getMessage().contains("broken.rules.linecheck"), "实际：" + e.getMessage());
        assertTrue(e.getMessage().contains("第 2 行"), "实际：" + e.getMessage());
    }

    @Test
    @DisplayName("算子参数个数不对时显式报错，不按缺省值补齐")
    void arityIsChecked() {
        RuleSource bad = new RuleSource("rules/arity.rules.linecheck", "REQUIRE caliber_text EQUALS RETIRED EXTRA\n");
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> RuleScriptEngineRegistry.withDefaults().compile(bad, LineRuleEngine.EXTENSION));
        assertEquals(DictionaryErrorCode.RULE_SYNTAX_ERROR, e.errorCode());
        assertTrue(e.getMessage().contains("需要 4 个字段"), "实际：" + e.getMessage());
        assertTrue(e.getMessage().contains("实际给出 5 个"), "实际：" + e.getMessage());
    }

    @Test
    @DisplayName("求值：REQUIRE 命中即违规，REJECT 命中才是违规")
    void evaluationSemantics() {
        RuleScriptEngineRegistry registry = RuleScriptEngineRegistry.withDefaults();

        RuleRunResult ok = registry.run(RULES, LineRuleEngine.EXTENSION,
                Map.of("caliber_code", "MT-OUT-DIAG-001", "caliber_name", "门诊诊断人次",
                        "caliber_text", "按挂号有效状态去重后的门诊诊断人次。",
                        "status", "PUBLISHED"));
        assertFalse(ok.blocked(), "实际拦截：" + ok.violations());
        assertEquals(List.of(), ok.violations());

        RuleRunResult pendingText = registry.run(RULES, LineRuleEngine.EXTENSION,
                Map.of("caliber_code", "MT-IN-DIS-002", "caliber_name", "出院诊断口径",
                        "caliber_text", "口径说明待定", "status", "PROPOSED"));
        assertTrue(pendingText.blocked());
        assertEquals(1, pendingText.violations().size(), "实际：" + pendingText.violations());
        assertTrue(pendingText.violations().get(0).contains("待定"), "实际：" + pendingText.violations());

        RuleRunResult retired = registry.run(RULES, LineRuleEngine.EXTENSION,
                Map.of("caliber_code", "MT-OUT-RX-001", "caliber_name", "门诊处方数",
                        "caliber_text", "按收费成功且未退方的门诊处方计数。",
                        "status", "RETIRED"));
        assertTrue(retired.blocked(), "REJECT status EQUALS RETIRED 命中时应阻断");

        RuleRunResult blank = registry.run(RULES, LineRuleEngine.EXTENSION,
                Map.of("caliber_code", "", "caliber_name", "空编码口径",
                        "caliber_text", "非空说明", "status", "PROPOSED"));
        assertTrue(blank.blocked());
    }

    @Test
    @DisplayName("缺引擎不静默跳过：折成带错误码的阻断结果返回")
    void missingEngineIsReportedNotSwallowed() {
        RuleRunResult r = RuleScriptEngineRegistry.withDefaults()
                .run(RULES, "derive", Map.of("caliber_code", "MT-OUT-DIAG-001"));

        assertTrue(r.blocked());
        assertEquals(DictionaryErrorCode.MISSING_ENGINE, r.errorCode());
        assertTrue(r.errorMessage().contains("Missing script engine 'derive'."));
        assertEquals(1, r.violations().size(), "失败原因须折成一条可核对记录：" + r.violations());
        assertTrue(r.violations().get(0).startsWith(DictionaryErrorCode.MISSING_ENGINE.name()),
                "实际：" + r.violations());
    }
}