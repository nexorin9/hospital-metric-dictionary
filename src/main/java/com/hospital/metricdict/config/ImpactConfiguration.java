package com.hospital.metricdict.config;

import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.graph.CycleExemptionRepository;
import com.hospital.metricdict.graph.DependencyCycleGuard;
import com.hospital.metricdict.graph.DerivedDependencySource;
import com.hospital.metricdict.impact.ChangeImpactService;
import com.hospital.metricdict.impact.RuleNoteLookup;
import com.hospital.metricdict.rule.DerivedEdgeSet;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.List;

/**
 * 变更影响清单与依赖环守卫的装配位。
 *
 * <p><b>为什么单独一个配置类，不并进 {@link DictionaryConfiguration}</b>：影响清单这条路径要
 * 多出「环豁免」这一份可查记录，且豁免要落到与口径同一份库里——同一份库才说得清
 * 「这条口径当时是在环里被人显式放行的」。把它并进主配置会让主配置同时管三件不相干的事，
 * 单独列一份，改动边界看得见。
 *
 * <p><b>为什么用 {@link ObjectProvider} 取派生边集合</b>：派生边来自规则运行，
 * 本轮还没有常驻的规则产出方。直接注入 {@code List<DerivedEdgeSet>} 时一个都没有，
 * 页面据此显示「本轮未产出派生边」而不是谎称派生栏为空即无派生关系；
 * 真实规则产出接进来时注册成 bean 即可，这里不用改。
 */
@Configuration
public class ImpactConfiguration {

    @Bean
    public CycleExemptionRepository cycleExemptionRepository(DataSource dataSource) {
        CycleExemptionRepository repository = new CycleExemptionRepository(dataSource);
        repository.initSchema();
        return repository;
    }

    @Bean
    public DerivedDependencySource derivedDependencySource(ObjectProvider<DerivedEdgeSet> edgeSets) {
        return () -> edgeSets.orderedStream().flatMap(s -> s.derivedEdges().stream()).toList();
    }

    @Bean
    public RuleNoteLookup ruleNoteLookup(ObjectProvider<DerivedEdgeSet> edgeSets) {
        List<DerivedEdgeSet> sets = edgeSets.orderedStream().toList();
        return sets.isEmpty() ? RuleNoteLookup.none() : RuleNoteLookup.ofRuleSets(sets);
    }

    /**
     * 依赖环守卫：发布前的唯一放行闸口。豁免必须带操作人与理由，
     * 理由为空直接拒绝放行——环里发布不是「系统判断可以」的事，是「有人签字承担」的事。
     */
    @Bean
    public DependencyCycleGuard dependencyCycleGuard(CaliberRepository calibers,
                                                     CaliberAuditRepository audits,
                                                     CycleExemptionRepository exemptions,
                                                     DerivedDependencySource derivedSource) {
        DependencyCycleGuard guard = new DependencyCycleGuard(calibers, audits, exemptions, derivedSource);
        guard.initSchema();
        return guard;
    }

    @Bean
    public ChangeImpactService changeImpactService(CaliberRepository calibers,
                                                  DependencyCycleGuard guard,
                                                  RuleNoteLookup ruleNotes) {
        return new ChangeImpactService(calibers, guard, ruleNotes);
    }
}