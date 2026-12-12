package com.hospital.metricdict.expand;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.caliber.SampleCaliberLoader;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.rule.CompiledRule;
import com.hospital.metricdict.rule.RuleEvaluation;
import com.hospital.metricdict.rule.RuleScriptEngine;
import com.hospital.metricdict.rule.RuleScriptEngineRegistry;
import com.hospital.metricdict.rule.RuleSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 候选集筛选：把展开表达式给出的口径层级 / 时间窗 / 排除条件落到字典条目上，
 * 再用发布前校验规则逐条过闸。
 *
 * <p>筛选顺序有意固定为「先粗后细」：先按生效期间与排除条件砍掉大部分条目，
 * 再做层级匹配（层级匹配要回溯父链，代价最高），最后才跑规则，
 * 避免为马上会被砍掉的条目白跑一次规则。
 *
 * <p>规则缺失或语法非法一律向上抛：规则没跑起来和「跑过了、没问题」对信息科是两件事，
 * 绝不静默放行整本字典。
 */
public final class CaliberSelector {

    private final CaliberRepository repository;
    private final RuleScriptEngineRegistry registry;

    public CaliberSelector(CaliberRepository repository, RuleScriptEngineRegistry registry) {
        this.repository = repository;
        this.registry = registry;
    }

    /**
     * @param accepted 通过全部筛选项、且未被规则挡下的口径
     * @param rejected 被挡下的口径及逐条原因（口径编码 → 原因）
     * @param warnings 非致命提示（父链缺失、规则缓存命中等）
     * @param cacheHit 编译产物是否命中指纹缓存
     * @param fingerprint 规则源码指纹，写进审计产物
     */
    public record Selection(List<Caliber> accepted, Map<String, List<String>> rejected,
                            List<String> warnings, boolean cacheHit, String fingerprint) {
        public Selection {
            accepted = List.copyOf(accepted);
            rejected = Map.copyOf(rejected);
            warnings = List.copyOf(warnings);
        }
    }

    /**
     * @throws DictionaryException 规则引擎缺失（MISSING_ENGINE）或规则语法非法（RULE_SYNTAX_ERROR）
     */
    public Selection select(List<Caliber> candidates, CaliberFacets facets,
                            RuleSource ruleSource, String extension) {
        List<String> warnings = new ArrayList<>();
        boolean cacheHit = registry.isCacheHit(ruleSource, extension);
        CompiledRule compiled = registry.compile(ruleSource, extension);
        if (cacheHit) {
            warnings.add("规则源码指纹命中编译缓存（" + compiled.fingerprint() + "），本轮复用上次编译产物");
        }
        RuleScriptEngine engine = registry.engineFor(extension);

        List<Caliber> accepted = new ArrayList<>();
        Map<String, List<String>> rejected = new LinkedHashMap<>();

        for (Caliber c : candidates) {
            if (c.status() == CaliberStatus.RETIRED) {
                reject(rejected, c, "口径已废止（RETIRED），归档版本可查但不进入展开候选");
                continue;
            }
            if (facets.hasWindow() && !facets.overlapsWindow(c.effectiveFrom(), c.effectiveTo())) {
                reject(rejected, c, "生效期间 %s ~ %s 与查询时间窗 %s ~ %s 无交集"
                        .formatted(c.effectiveFrom(), c.effectiveTo() == null ? "（现行）" : c.effectiveTo(),
                                facets.windowFrom() == null ? "不限" : facets.windowFrom(),
                                facets.windowTo() == null ? "不限" : facets.windowTo()));
                continue;
            }
            String excluded = matchExclusion(c, facets);
            if (excluded != null) {
                reject(rejected, c, "命中排除条件 '" + excluded + "'");
                continue;
            }
            if (facets.hasLevel() && !inLevel(c, facets.level(), warnings)) {
                reject(rejected, c, "不属于指定口径层级 '" + facets.level() + "'");
                continue;
            }
            RuleEvaluation evaluation = engine.evaluate(compiled, SampleCaliberLoader.factsOf(c));
            if (evaluation.blocked()) {
                reject(rejected, c, "未通过发布前校验规则：" + String.join("；", evaluation.violations()));
                continue;
            }
            accepted.add(c);
        }
        return new Selection(accepted, rejected, warnings, cacheHit, compiled.fingerprint());
    }

    /** 排除条件按编码或名称包含匹配，避免把「相似但不同」的条目误伤。 */
    private String matchExclusion(Caliber c, CaliberFacets facets) {
        for (String token : facets.exclusions()) {
            if (c.caliberCode().contains(token) || c.caliberName().contains(token)) {
                return token;
            }
        }
        return null;
    }

    /** 层级匹配：自身编码或任一祖先编码等于 level 值。 */
    private boolean inLevel(Caliber c, String level, List<String> warnings) {
        if (c.caliberCode().equals(level)) {
            return true;
        }
        try {
            for (Caliber anc : repository.ancestors(c.caliberCode())) {
                if (anc.caliberCode().equals(level)) {
                    return true;
                }
            }
            return false;
        } catch (DictionaryException e) {
            warnings.add("口径 '" + c.caliberCode() + "' 层级回溯失败（" + e.code() + "），已按不命中处理：" + e.getMessage());
            return false;
        }
    }

    private static void reject(Map<String, List<String>> rejected, Caliber c, String reason) {
        rejected.computeIfAbsent(c.caliberCode() + " v" + c.version(), k -> new ArrayList<>()).add(reason);
    }
}
