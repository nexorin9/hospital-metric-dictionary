package com.hospital.metricdict.rule;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.graph.DependencyEdge;
import com.hospital.metricdict.graph.DependencyEdgeType;
import com.hospital.metricdict.graph.DependencyGraph;
import com.hospital.metricdict.graph.DependencyGraphBuilder;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规则执行管线验收：扩展名分发 → 编译缓存 → 派生边入图 → 规则指纹入审计。
 *
 * <p>审计走内存库（jdbc:h2:mem:），只存在于测试数据层，不写任何真实院内库。
 */
class RulePipelineTest {

    /** 一条规则同时含校验断言与两条派生声明。 */
    private static final String RULES_TEXT = """
            # 出院口径发布前校验 + 派生依赖
            REQUIRE caliber_code NOT_BLANK
            REQUIRE caliber_text NOT_CONTAINS 待定
            REJECT   status        EQUALS RETIRED
            DERIVE   MT-OUT-DIAG-001 DEPENDS_ON MT-REG-VISIT-000
            DERIVE   MT-OUT-DIAG-001 DEPENDS_ON MT-REG-DRG-000
            """;

    private static final String RULE_NAME = "sample-data/calibers.rules.linecheck";

    private RuleAuditRepository audits;
    private RulePipeline pipeline;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:rule-pipeline-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        audits = new RuleAuditRepository(ds);
        audits.initSchema();
        pipeline = new RulePipeline(RuleScriptEngineRegistry.withDefaults()).withAudit(audits);
    }

    private static Map<String, Object> facts() {
        return Map.of(
                "caliber_code", "MT-OUT-DIAG-001",
                "caliber_text", "按出院诊断主诊断去重后的出院人次。",
                "status", "PROPOSED");
    }

    @Test
    @DisplayName("端到端：一条规则产出 2 条 derived 边并进入依赖图，边上带规则指纹")
    void oneRuleProducesTwoDerivedEdgesIntoGraph() {
        RuleSource rules = new RuleSource(RULE_NAME, RULES_TEXT);

        RulePipelineResult r = pipeline.run(rules, LineRuleEngine.EXTENSION, facts(), "zhangsan", Instant.now());

        assertFalse(r.blocked(), "实际拦截：" + r.violations());
        assertEquals(2, r.derivedEdgeCount(), "一条规则应产出 2 条派生边，实际：" + r.derivedEdges());
        for (DependencyEdge e : r.derivedEdges()) {
            assertEquals(DependencyEdgeType.DERIVED, e.type(), "派生边必须标 derived，不能混成 declared");
            assertEquals(r.ruleFingerprint(), e.basisDigest(), "派生边须带上产出它的规则指纹");
            assertEquals("MT-OUT-DIAG-001", e.from());
        }
        assertEquals(List.of("MT-REG-DRG-000", "MT-REG-VISIT-000"),
                r.derivedEdges().stream().map(DependencyEdge::to).sorted().toList());

        // 派生边直喂依赖图构建器，与登记声明边并进同一张图
        List<Caliber> calibers = List.of(
                caliber("MT-OUT-DIAG-001", List.of()),
                caliber("MT-REG-VISIT-000", List.of()),
                caliber("MT-REG-DRG-000", List.of()));
        DependencyGraph graph = new DependencyGraphBuilder(calibers, r.derived()).build();

        assertEquals(2, graph.edgesOfType(DependencyEdgeType.DERIVED).size(), "两条派生边都应进图");
        assertEquals(2, graph.outEdgesOf("MT-OUT-DIAG-001").size());
        assertTrue(graph.edges().stream()
                        .filter(e -> e.type() == DependencyEdgeType.DERIVED)
                        .allMatch(e -> e.basisDigest().equals(r.ruleFingerprint())),
                "图内派生边须与规则指纹一致");
        assertTrue(graph.detectCycles().isEmpty(), "两条单向依赖不应构成环");
    }

    @Test
    @DisplayName("编译缓存：同指纹两次执行只编译一次，指纹不变")
    void sameFingerprintCompilesOnce() {
        RuleSource rules = new RuleSource(RULE_NAME, RULES_TEXT);

        RulePipelineResult first = pipeline.run(rules, LineRuleEngine.EXTENSION, facts());
        assertFalse(first.cacheHit(), "首次执行不应命中缓存");
        assertEquals(1, pipeline.compileStats().compiles());

        RulePipelineResult second = pipeline.run(rules, LineRuleEngine.EXTENSION, facts());
        assertTrue(second.cacheHit(), "同源码指纹应命中编译缓存");
        assertEquals(first.ruleFingerprint(), second.ruleFingerprint());
        assertEquals(2, second.derivedEdgeCount(), "命中缓存时派生边照样产出");
        assertEquals(1, pipeline.compileStats().compiles(), "同指纹只编译一次");
        assertEquals(1, pipeline.compileStats().cacheHits());
    }

    @Test
    @DisplayName("改规则源码：指纹变化、缓存失效可查，审计里能对出新旧指纹")
    void editedSourceChangesFingerprintAndIsAuditable() {
        RuleSource v1 = new RuleSource(RULE_NAME, RULES_TEXT);
        pipeline.run(v1, LineRuleEngine.EXTENSION, facts());
        String fp1 = audits.distinctFingerprints(RULE_NAME).get(0);

        RuleSource v2 = new RuleSource(RULE_NAME, RULES_TEXT + "REQUIRE caliber_name NOT_BLANK\n");
        RulePipelineResult changed = pipeline.run(v2, LineRuleEngine.EXTENSION, facts());

        assertNotEquals(fp1, changed.ruleFingerprint(), "源码改动后指纹必须变化");
        assertFalse(changed.cacheHit(), "指纹变化后旧编译产物不再复用");
        assertEquals(2, pipeline.compileStats().compiles(), "两次不同源码应各编译一次");
        assertEquals(2, pipeline.compileStats().cachedArtifacts());

        // 审计：同一规则名下能对出新旧两个指纹及其执行次数
        List<String> fingerprints = audits.distinctFingerprints(RULE_NAME);
        assertEquals(List.of(fp1, changed.ruleFingerprint()), fingerprints);

        RulePipeline.FingerprintChange fc = pipeline.fingerprintChange(RULE_NAME).orElseThrow();
        assertEquals(RULE_NAME, fc.ruleName());
        assertEquals(fp1, fc.previousFingerprint());
        assertEquals(changed.ruleFingerprint(), fc.currentFingerprint());
        assertFalse(fc.isFirstVersion());
        assertEquals(2, fc.changedRuns(), "新指纹下已执行 2 次（校验 + 派生各一行）");
    }

    @Test
    @DisplayName("审计行：校验结论与派生边各一行，均含 rule_fingerprint 与规则版本说明")
    void auditRowsCarryFingerprintAndVersionNote() {
        RuleSource rules = new RuleSource(RULE_NAME, RULES_TEXT);

        RulePipelineResult r = pipeline.run(rules, LineRuleEngine.EXTENSION, facts(), "zhangsan", null);

        assertEquals(2, r.auditEntries().size(), "一次执行写两行审计：校验结论 + 派生边");
        List<RuleAuditEntry> validate = audits.replayFor(RULE_NAME, "MT-OUT-DIAG-001");
        assertEquals(1, validate.size());
        assertEquals(RuleAuditEntry.ACTION_VALIDATE, validate.get(0).action());
        assertEquals(r.ruleFingerprint(), validate.get(0).ruleFingerprint());
        assertEquals("校验通过", validate.get(0).conclusion());
        assertTrue(validate.get(0).ruleVersionNote().contains("引擎 linecheck"), "实际：" + validate.get(0).ruleVersionNote());
        assertTrue(validate.get(0).ruleVersionNote().contains("本次重新编译"), "实际：" + validate.get(0).ruleVersionNote());
        assertEquals("zhangsan", validate.get(0).operator());

        RuleAuditEntry derive = audits.replay(RULE_NAME).stream()
                .filter(RuleAuditEntry::isDerivation).findFirst().orElseThrow();
        assertEquals(r.ruleFingerprint(), derive.ruleFingerprint());
        assertTrue(derive.conclusion().contains("MT-OUT-DIAG-001→MT-REG-VISIT-000"), "实际：" + derive.conclusion());
        assertTrue(derive.conclusion().contains("MT-OUT-DIAG-001→MT-REG-DRG-000"), "实际：" + derive.conclusion());
        assertEquals(RuleAuditEntry.RULE_LEVEL, derive.caliberCode());
    }

    @Test
    @DisplayName("违规与失败都照实出结论：违规进校验审计，缺引擎阻断且指纹仍可追")
    void violationsAndFailuresAreAuditedNotSwallowed() {
        RuleSource v1 = new RuleSource(RULE_NAME, RULES_TEXT);
        pipeline.run(v1, LineRuleEngine.EXTENSION,
                Map.of("caliber_code", "MT-IN-DIS-002", "caliber_text", "口径说明待定", "status", "PROPOSED"));
        // 违规条目报的是规则文件里的真实行号（首行是注释，断言在第 3 行），不是"第几个断言"
        assertEquals("校验未通过：要求 caliber_text 不得包含 '待定'（第 3 行），实际取值为 '口径说明待定'",
                audits.replayFor(RULE_NAME, "MT-IN-DIS-002").get(0).conclusion());

        RulePipelineResult missing = pipeline.run(v1, "derive", facts());
        assertTrue(missing.blocked());
        assertEquals(DictionaryErrorCode.MISSING_ENGINE, missing.errorCode());
        assertEquals(0, missing.derivedEdgeCount(), "规则没跑起来就不产出派生边");
        assertFalse(pipeline.allPassed(List.of(missing)), "缺引擎的执行不算通过");
        assertEquals(RuleFingerprint.sha1(RULES_TEXT), missing.ruleFingerprint(), "失败时指纹仍要能追回是哪一版规则");

        RulePipelineResult broken = pipeline.run(new RuleSource("rules/bad.rules.linecheck", "WISHH caliber_text NOT_BLANK\n"),
                LineRuleEngine.EXTENSION, facts());
        assertEquals(DictionaryErrorCode.RULE_SYNTAX_ERROR, broken.errorCode());
        assertTrue(broken.violations().get(0).contains("第 1 行"), "实际：" + broken.violations());
    }

    @Test
    @DisplayName("派生声明写错算子时语法报错，不按缺省值补齐")
    void deriveRequiresDependsOn() {
        RuleSource bad = new RuleSource("rules/bad-derive.rules.linecheck",
                "DERIVE MT-OUT-DIAG-001 EQUALS MT-REG-VISIT-000\n");

        RulePipelineResult r = pipeline.run(bad, LineRuleEngine.EXTENSION, facts());
        assertEquals(DictionaryErrorCode.RULE_SYNTAX_ERROR, r.errorCode());
        assertTrue(r.errorMessage().contains("DEPENDS_ON"), "实际：" + r.errorMessage());
    }

    private static Caliber caliber(String code, List<String> declaredDownstream) {
        return Caliber.builder()
                .caliberCode(code)
                .version(1)
                .caliberName(code + "-name")
                .caliberText("口径说明")
                .parentCode("MT-PARENT-000")
                .status(CaliberStatus.PUBLISHED)
                .declaredDownstream(declaredDownstream)
                .updatedAt(Instant.now())
                .build();
    }
}
