package com.hospital.metricdict.rule;

import com.hospital.metricdict.graph.DependencyEdge;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 校验/派生规则执行管线：<b>加载 → 按扩展名分发 → 执行 → 产出校验结论与派生边 → 入审计</b>。
 *
 * <p>把四件事接成一条，而不是让调用方分别去碰引擎、缓存、依赖图和审计表：
 * <ol>
 *   <li><b>分发</b>：按规则文件扩展名取引擎。没注册就报 {@code MISSING_ENGINE}，
 *       绝不退回默认引擎——退回会让信息科以为这条规则真的跑过了；</li>
 *   <li><b>编译缓存</b>：以「扩展名@源码 SHA-1」为键复用编译产物。同指纹只编译一次；
 *       改了源码指纹就变、缓存自然失效，且这次失效在 {@link #compileStats()} 与
 *       {@link #fingerprintChange} 里都查得到，不是悄悄换了一版规则；</li>
 *   <li><b>产出</b>：{@code DERIVE 上游口径 DEPENDS_ON 下游口径} 产出派生边，
 *       强制标记 {@code derived} 并把规则指纹随边带走；</li>
 *   <li><b>入审计</b>：校验结论与派生边各写一行规则审计，都带 {@code rule_fingerprint}
 *       与规则版本说明，事后能逐条对出「这条边是哪一版规则连出来的」。</li>
 * </ol>
 *
 * <p>审计仓储可缺省（{@link #withAudit} 不接），此时只在结果里返回应当写入的审计行，
 * 由上层决定落不落库——但派生边与校验结论<b>不会</b>因为没审计就少产出。
 */
public final class RulePipeline {

    private final RuleScriptEngineRegistry registry;
    private final RuleAuditRepository auditRepository;

    private int compiles;
    private int cacheHits;
    private int runs;

    public RulePipeline(RuleScriptEngineRegistry registry) {
        if (registry == null) {
            throw new IllegalArgumentException("规则管线需要一个引擎注册表，否则无法按扩展名分发");
        }
        this.registry = registry;
        this.auditRepository = null;
    }

    private RulePipeline(RuleScriptEngineRegistry registry, RuleAuditRepository auditRepository) {
        this.registry = registry;
        this.auditRepository = auditRepository;
    }

    public RulePipeline withAudit(RuleAuditRepository repository) {
        return new RulePipeline(registry, repository);
    }

    public RuleScriptEngineRegistry registry() {
        return registry;
    }

    /** 不带口径上下文的规则级执行（口径记为 {@code *}）。 */
    public RulePipelineResult run(RuleSource source, String extension) {
        return run(source, extension, Map.of(), "unknown", Instant.now());
    }

    public RulePipelineResult run(RuleSource source, String extension, Map<String, Object> facts) {
        return run(source, extension, facts, "unknown", Instant.now());
    }

    /**
     * 执行一条规则。
     *
     * @param facts    被校验的口径事实；缺字段按空串判定（缺字段正是校验要拦下的那一类）
     * @param operator 执行发起人；模型路径传 {@code model}
     * @param at       执行时间，便于回放时逐条对齐
     */
    public RulePipelineResult run(RuleSource source, String extension,
                                  Map<String, Object> facts, String operator, Instant at) {
        if (source == null) {
            throw new IllegalArgumentException("规则管线需要一条待执行的规则");
        }
        String fingerprint = RuleFingerprint.sha1(source.source());
        boolean cacheHit = registry.isCacheHit(source, extension);
        runs++;
        if (cacheHit) {
            cacheHits++;
        } else {
            compiles++;
        }

        RuleRunResult runResult = registry.run(source, extension, facts);
        String versionNote = versionNote(source, extension, runResult, cacheHit);
        String caliberCode = caliberCodeOf(facts);

        DerivedEdgeSet derived = DerivedEdgeSet.empty(source.name(), fingerprint);
        List<String> violations;
        if (runResult.errorCode() != null) {
            violations = runResult.violations();
        } else {
            violations = runResult.evaluation().violations();
            derived = collectDerivedEdges(source, runResult.compiled(), fingerprint);
        }

        List<RuleAuditEntry> audits = new ArrayList<>();
        audits.add(writeAudit(source, extension, fingerprint, versionNote, RuleAuditEntry.ACTION_VALIDATE,
                caliberCode, conclusionOf(violations), operator, at));
        if (!derived.isEmpty()) {
            audits.add(writeAudit(source, extension, fingerprint, versionNote, RuleAuditEntry.ACTION_DERIVE,
                    RuleAuditEntry.RULE_LEVEL,
                    "产出 " + derived.size() + " 条派生依赖边：" + describeEdges(derived), operator, at));
        }

        return new RulePipelineResult(source.name(), extension, fingerprint, versionNote, cacheHit,
                violations, derived, audits, runResult.errorCode(), runResult.errorMessage());
    }

    /** 顺序跑一串规则，任一条阻断即返回本条结果（不吞也不跳过后面的失败）。 */
    public List<RulePipelineResult> runAll(List<RuleSource> sources, String extension,
                                           Map<String, Object> facts, String operator) {
        List<RulePipelineResult> out = new ArrayList<>();
        for (RuleSource s : sources) {
            out.add(run(s, extension, facts, operator, Instant.now()));
        }
        return out;
    }

    public boolean allPassed(List<RulePipelineResult> results) {
        return results.stream().allMatch(RulePipelineResult::passed);
    }

    /** 把多次执行的派生边合并成一个集合，直接喂 {@code DependencyGraphBuilder}。 */
    public static DerivedEdgeSet merge(List<RulePipelineResult> results) {
        if (results.size() == 1) {
            return results.get(0).derived();
        }
        List<DependencyEdge> edges = new ArrayList<>();
        StringBuilder names = new StringBuilder();
        String fingerprint = RuleFingerprint.sha1(results.stream()
                .map(r -> r.ruleName() + "\n" + r.ruleFingerprint())
                .reduce("", (a, b) -> a + b + "\n"));
        for (RulePipelineResult r : results) {
            edges.addAll(r.derivedEdges());
            if (names.length() > 0) {
                names.append(" + ");
            }
            names.append(r.ruleName());
        }
        return new DerivedEdgeSet(names.toString(), fingerprint, edges);
    }

    /** 编译缓存运行统计：改规则后 {@code compiles} 会增加，不复用旧产物。 */
    public record CompileStats(int runs, int compiles, int cacheHits, int cachedArtifacts) {
        public int cacheHitRate() {
            return runs == 0 ? 0 : (int) Math.round(100.0 * cacheHits / runs);
        }
    }

    public CompileStats compileStats() {
        return new CompileStats(runs, compiles, cacheHits, registry.compiledCacheSize());
    }

    /**
     * 规则源码指纹的一次变更。
     *
     * @param ruleName           规则文件名
     * @param previousFingerprint 上一版源码指纹；此前只有一版时为 {@code null}
     * @param currentFingerprint 当前版源码指纹
     * @param changedRuns        当前指纹已执行的次数
     */
    public record FingerprintChange(String ruleName,
                                    String previousFingerprint,
                                    String currentFingerprint,
                                    int changedRuns) {
        public boolean isFirstVersion() {
            return previousFingerprint == null;
        }
    }

    /**
     * 查该规则最近一次源码指纹变更（依赖规则执行审计表）。从未执行过返回空。
     * 界面上的「这条派生边出自哪一版规则、上版是什么」直接读它。
     */
    public Optional<FingerprintChange> fingerprintChange(String ruleName) {
        if (auditRepository == null) {
            return Optional.empty();
        }
        List<String> fingerprints = auditRepository.distinctFingerprints(ruleName);
        if (fingerprints.isEmpty()) {
            return Optional.empty();
        }
        String current = fingerprints.get(fingerprints.size() - 1);
        String previous = fingerprints.size() >= 2 ? fingerprints.get(fingerprints.size() - 2) : null;
        int changedRuns = 0;
        for (RuleAuditEntry e : auditRepository.replay(ruleName)) {
            if (current.equals(e.ruleFingerprint())) {
                changedRuns++;
            }
        }
        return Optional.of(new FingerprintChange(ruleName, previous, current, changedRuns));
    }

    private DerivedEdgeSet collectDerivedEdges(RuleSource source, CompiledRule compiled, String fingerprint) {
        List<DependencyEdge> edges = new ArrayList<>();
        for (RuleStatement st : compiled.statements()) {
            if (!st.isDerivation()) {
                continue;
            }
            // 指纹随边一起带走：边上不记指纹，事后没人说得清这条 derived 是哪一版规则连的
            edges.add(DependencyEdge.derived(st.upstreamCode(), st.downstreamCode(), fingerprint));
        }
        return new DerivedEdgeSet(source.name(), fingerprint, edges);
    }

    private RuleAuditEntry writeAudit(RuleSource source, String extension, String fingerprint, String versionNote,
                                      String action, String caliberCode, String conclusion,
                                      String operator, Instant at) {
        if (auditRepository == null) {
            // 没接审计仓储时也返回应写的那一行，调用方自行落库；指纹与版本说明不会因此丢掉
            return new RuleAuditEntry(0L, source.name(), extension, fingerprint, versionNote,
                    action, caliberCode == null ? RuleAuditEntry.RULE_LEVEL : caliberCode,
                    conclusion, operator == null ? "unknown" : operator, at);
        }
        return auditRepository.append(source.name(), extension, fingerprint, versionNote, action,
                caliberCode, conclusion, operator, at);
    }

    private static String versionNote(RuleSource source, String extension, RuleRunResult r, boolean cacheHit) {
        String compiled = r.compiled() == null
                ? "未编译"
                : "编译 " + r.compiled().statements().size() + " 条";
        return "规则 " + source.name() + " · 引擎 " + extension + " · " + compiled
                + (cacheHit ? " · 命中编译缓存" : " · 本次重新编译");
    }

    private static String conclusionOf(List<String> violations) {
        if (violations.isEmpty()) {
            return "校验通过";
        }
        return "校验未通过：" + String.join("；", violations);
    }

    private static String describeEdges(DerivedEdgeSet set) {
        List<String> parts = new ArrayList<>();
        for (DependencyEdge e : set.edges()) {
            parts.add(e.from() + "→" + e.to());
        }
        return String.join("、", parts);
    }

    private static String caliberCodeOf(Map<String, Object> facts) {
        if (facts == null) {
            return RuleAuditEntry.RULE_LEVEL;
        }
        Object code = facts.get("caliber_code");
        return code == null || String.valueOf(code).isBlank() ? RuleAuditEntry.RULE_LEVEL : String.valueOf(code);
    }
}
