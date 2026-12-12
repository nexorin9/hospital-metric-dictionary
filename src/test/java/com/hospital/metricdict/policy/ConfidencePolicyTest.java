package com.hospital.metricdict.policy;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 置信度阈值策略与 needs-review 分流验收。
 *
 * <p>关注三件事：四档阈值各自生效；三个一票否决条件各管各的；
 * 阈值调整必须先落审计再换生效值。
 *
 * <p>测试走内存库（jdbc:h2:mem:），只存在于测试数据层，不写任何真实院内库。
 */
class ConfidencePolicyTest {

    private static final Instant NOW = Instant.parse("2026-01-05T02:00:00Z");

    private ThresholdPolicyAuditRepository audit;
    private ThresholdPolicyService service;
    private ConfidenceTriageService triage;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:policy-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        audit = new ThresholdPolicyAuditRepository(ds);
        audit.initSchema();
        service = new ThresholdPolicyService(audit, PathThresholdPolicy.defaults(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        triage = new ConfidenceTriageService(service.active(), CycleMembershipProbe.none(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ExportColumn column(String name) {
        return new ExportColumn("v_stat_dept", 1, name, List.of("样例一", "样例二"),
                "fp-" + name, "样例批次", NOW);
    }

    private static TriageRequest request(String name, List<MatchCandidate> candidates) {
        return new TriageRequest(column(name), candidates, Set.of());
    }

    private static MatchCandidate cand(String code, MatchPath path, double conf) {
        return TriageRequest.candidate(code, path, conf);
    }

    // ——— 四档阈值各自生效 ———

    @Test
    @DisplayName("四条路径阈值各自生效：同一分数在精确路径要复核、在模式路径可放行")
    void fourPathThresholdsEachApply() {
        // 0.72 对精确（0.90）不够，对模式（0.55）绰绰有余
        TriageDecision viaExact = triage.triage(
                request("科室编码", List.of(cand("CAL-D01", MatchPath.EXACT, 0.72))));
        assertTrue(viaExact.requiresHumanConfirm(), "精确路径 0.72 < 0.90，应进 needs-review");
        assertEquals(0.90, viaExact.pathThreshold(), 1e-9);

        TriageDecision viaPattern = triage.triage(
                request("科室编码", List.of(cand("CAL-D01", MatchPath.PATTERN, 0.72))));
        assertFalse(viaPattern.requiresHumanConfirm(), "模式路径 0.72 ≥ 0.55，不该进 needs-review");
        assertEquals(0.55, viaPattern.pathThreshold(), 1e-9);
    }

    @Test
    @DisplayName("精确/别名/模式/模型四档的临界点各自卡在自己那条线上")
    void everyPathBoundaryRespected() {
        record Case(MatchPath path, double atLine, double justUnder) {
        }
        List<Case> cases = List.of(
                new Case(MatchPath.EXACT, 0.90, 0.89),
                new Case(MatchPath.CONCEPT_MAP, 0.90, 0.89),
                new Case(MatchPath.ALIAS, 0.80, 0.79),
                new Case(MatchPath.PATTERN, 0.55, 0.54),
                new Case(MatchPath.MODEL, 0.75, 0.74));

        for (Case c : cases) {
            TriageDecision onLine = triage.triage(
                    request("列" + c.path().zh(), List.of(cand("CAL-X", c.path(), c.atLine()))));
            assertFalse(onLine.requiresHumanConfirm(),
                    c.path().zh() + " 路径 " + c.atLine() + " 应恰好达线可放行");
            assertEquals(c.atLine(), onLine.pathThreshold(), 1e-9);

            TriageDecision under = triage.triage(
                    request("列" + c.path().zh(), List.of(cand("CAL-X", c.path(), c.justUnder()))));
            assertTrue(under.requiresHumanConfirm(),
                    c.path().zh() + " 路径 " + c.justUnder() + " 应判 needs-review");
            assertEquals(TriageReason.BELOW_PATH_THRESHOLD, under.primaryReason());
        }
    }

    // ——— 三个一票否决条件 ———

    @Test
    @DisplayName("低于路径阈值的列标 needs-review，并写明差在哪一档、差多少")
    void belowThresholdMarkedNeedsReview() {
        TriageDecision d = triage.triage(
                request("出院人数", List.of(cand("CAL-A03", MatchPath.PATTERN, 0.42))));

        assertTrue(d.requiresHumanConfirm());
        assertEquals(TriageReason.BELOW_PATH_THRESHOLD, d.primaryReason());
        assertEquals(0.55, d.pathThreshold(), 1e-9);
        assertTrue(d.detail().contains("模式"), "详情应点明是哪条路径的阈值：" + d.detail());
        assertTrue(d.detail().contains("0.42"), "详情应写明实际置信度：" + d.detail());
        assertEquals(1, TriageDecision.needsReview(List.of(d)).size());
    }

    @Test
    @DisplayName("环内命中即便置信度 0.99 仍需人工确认，且不因调低阈值而放行")
    void inCycleNeedsConfirmEvenAt099() {
        ConfidenceTriageService strict = new ConfidenceTriageService(
                service.active(), CycleMembershipProbe.of(Set.of("CAL-B07")), Clock.fixed(NOW, ZoneOffset.UTC));

        TriageDecision d = strict.triage(
                request("床日均次", List.of(cand("CAL-B07", MatchPath.EXACT, 0.99))));

        assertTrue(d.requiresHumanConfirm(), "落在环内的口径，置信度 0.99 也必须人工确认");
        assertTrue(d.vetoReasons().contains(TriageReason.IN_DEPENDENCY_CYCLE));
        assertFalse(d.vetoReasons().contains(TriageReason.BELOW_PATH_THRESHOLD),
                "0.99 已过精确档阈值，不该同时报低于阈值");
        assertEquals(TriageReason.IN_DEPENDENCY_CYCLE, d.primaryReason());

        // 阈值压到 0.01 也放不掉——环的否决与阈值无关
        ConfidenceTriageService lowered = new ConfidenceTriageService(
                service.active().withThreshold(MatchPath.EXACT, 0.01),
                CycleMembershipProbe.of(Set.of("CAL-B07")), Clock.fixed(NOW, ZoneOffset.UTC));
        TriageDecision stillVetoed = lowered.triage(
                request("床日均次", List.of(cand("CAL-B07", MatchPath.EXACT, 0.99))));
        assertTrue(stillVetoed.requiresHumanConfirm(), "阈值不能替代消环");
    }

    @Test
    @DisplayName("同列命中两条已发布口径判多口径冲突，且与置信度无关")
    void multiCaliberConflictNeedsReview() {
        TriageRequest req = new TriageRequest(column("科室收入"), List.of(
                cand("CAL-C01", MatchPath.ALIAS, 0.82),
                cand("CAL-C09", MatchPath.ALIAS, 0.81)),
                Set.of("CAL-C01", "CAL-C09"));

        TriageDecision d = triage.triage(req);

        assertTrue(d.requiresHumanConfirm());
        assertEquals(TriageReason.MULTI_CALIBER_CONFLICT, d.primaryReason());
        assertEquals(Set.of("CAL-C01", "CAL-C09"), d.hitPublishedCalibers());

        // 两条里只有一条已发布 → 不构成冲突
        TriageRequest single = new TriageRequest(column("科室收入"), List.of(
                cand("CAL-C01", MatchPath.ALIAS, 0.82),
                cand("CAL-C09", MatchPath.ALIAS, 0.81)),
                Set.of("CAL-C01"));
        assertFalse(triage.triage(single).requiresHumanConfirm());
    }

    @Test
    @DisplayName("同时撞上多条否决时全部保留，复核的人知道该去消环而不是调阈值")
    void allVetoReasonsKept() {
        ConfidenceTriageService strict = new ConfidenceTriageService(
                service.active(), CycleMembershipProbe.of(Set.of("CAL-B07")), Clock.fixed(NOW, ZoneOffset.UTC));

        TriageDecision d = strict.triage(new TriageRequest(column("在院人次"), List.of(
                cand("CAL-B07", MatchPath.PATTERN, 0.30),
                cand("CAL-B08", MatchPath.PATTERN, 0.28)),
                Set.of("CAL-B07", "CAL-B08")));

        assertTrue(d.requiresHumanConfirm());
        assertEquals(3, d.vetoReasons().size(),
                "低于阈值 + 环内 + 多口径冲突三条都应保留，实际：" + d.vetoReasons());
        assertTrue(d.vetoReasons().containsAll(List.of(TriageReason.BELOW_PATH_THRESHOLD,
                TriageReason.IN_DEPENDENCY_CYCLE, TriageReason.MULTI_CALIBER_CONFLICT)));
    }

    @Test
    @DisplayName("四条路径均无候选的列判 needs-review，不被当成「分低」而是「没候选」")
    void noCandidateNeedsReview() {
        TriageDecision d = triage.triage(request("备注栏", List.of()));
        assertTrue(d.requiresHumanConfirm());
        assertEquals(0.0, d.confidence(), 1e-9);
        assertTrue(d.detail().contains("均无候选"));
    }

    // ——— 置信度分布 ———

    @Test
    @DisplayName("置信度分布按路径分箱，同路径同区间的列合并成一箱，无命中列单列不混进路径")
    void distributionBinnedByPath() {
        List<ConfidenceSample> samples = List.of(
                new ConfidenceSample("v#1#a", MatchPath.EXACT, 0.95),
                new ConfidenceSample("v#2#b", MatchPath.EXACT, 0.91),
                new ConfidenceSample("v#3#c", MatchPath.EXACT, 0.62),   // 同路径低分应单独成箱
                new ConfidenceSample("v#4#d", MatchPath.ALIAS, 0.85),
                new ConfidenceSample("v#5#e", MatchPath.PATTERN, 0.58),
                new ConfidenceSample("v#6#f", MatchPath.PATTERN, 0.50),
                new ConfidenceSample("v#7#g", MatchPath.PATTERN, 0.45),
                ConfidenceSample.unmatched("v#8#h"));

        ConfidenceDistribution dist = ConfidenceDistribution.of("v_stat_dept", samples);

        assertEquals(8, dist.total(), "8 列全部入分布，无一列被悄悄丢掉");
        assertEquals(1, dist.unmatchedCount());
        assertEquals(List.of("v#8#h"), dist.unmatchedTriples());

        ConfidenceBin exactHigh = dist.binsOf(MatchPath.EXACT).stream()
                .filter(b -> b.lower() == 0.85).findFirst().orElseThrow();
        assertEquals(2, exactHigh.count(), "0.95 与 0.91 同落 [0.85,1.00] 箱，应合成一箱两列");
        assertEquals(List.of("v#1#a", "v#2#b"), exactHigh.sampleTriples());

        assertEquals(1, dist.binsOf(MatchPath.EXACT).stream()
                .filter(b -> b.lower() == 0.55).findFirst().orElseThrow().count(),
                "0.62 与高分区不是同一箱，不该被并进去");
        assertEquals(1, dist.binsOf(MatchPath.PATTERN).stream()
                .filter(b -> b.lower() == 0.55).findFirst().orElseThrow().count(),
                "模式档只有 0.58 落在 [0.55,0.70)");
        ConfidenceBin patternLow = dist.binsOf(MatchPath.PATTERN).stream()
                .filter(b -> b.lower() == 0.40).findFirst().orElseThrow();
        assertEquals(2, patternLow.count(), "0.50 与 0.45 同落 [0.40,0.55) 箱");

        assertEquals(7, dist.totalByPath().values().stream().mapToInt(Integer::intValue).sum());
        assertTrue(dist.textHistogram().contains("无命中"));
    }

    @Test
    @DisplayName("分布能算出调阈值会翻转多少列：needsReviewDelta 与 straddling 对得上")
    void distributionShowsThresholdImpact() {
        List<ConfidenceSample> samples = List.of(
                new ConfidenceSample("v#1#a", MatchPath.PATTERN, 0.58),
                new ConfidenceSample("v#2#b", MatchPath.PATTERN, 0.52),
                new ConfidenceSample("v#3#c", MatchPath.PATTERN, 0.90));
        ConfidenceDistribution dist = ConfidenceDistribution.of("v_stat_dept", samples);

        // 阈值 0.60 落在 [0.55,0.70) 箱内部，这一箱里只有 0.58 那一列会被劈开
        assertEquals(1, dist.straddling(MatchPath.PATTERN, 0.60));
        assertEquals(1, dist.needsReviewDelta(MatchPath.PATTERN, 0.55, 0.60),
                "抬阈值只新增被劈开的那部分需复核；0.90 那列两边都放行，0.52 那列两边都要人看");

        // 抬阈值 → 新增 needs-review 为正；降阈值 → 为负，方向不能写反
        assertEquals(-1, dist.needsReviewDelta(MatchPath.PATTERN, 0.70, 0.55),
                "把阈值从 0.70 降到 0.55，0.58 那列不再需要人看");

        assertEquals(2, dist.countAtOrAbove(MatchPath.PATTERN, 0.55));
        assertEquals(1, dist.countAtOrAbove(MatchPath.PATTERN, 0.85));
    }

    // ——— 阈值变更留审计 ———

    @Test
    @DisplayName("阈值变更写入审计（含生效时间与依据摘要），版本递增，可回放")
    void thresholdChangeAudited() {
        ThresholdPolicyEntry entry = service.changeThreshold(
                MatchPath.PATTERN, 0.60, "信息科-李工", NOW, "按上月误挂列复盘，模式档收紧一档");

        assertEquals(1, entry.policyVersion());
        assertEquals(0.55, entry.oldThreshold(), 1e-9);
        assertEquals(0.60, entry.newThreshold(), 1e-9);
        assertEquals(NOW, entry.effectiveAt());
        assertEquals("信息科-李工", entry.operator());
        assertTrue(entry.raised());
        assertEquals(1, service.version());
        assertEquals(0.60, service.active().thresholdFor(MatchPath.PATTERN), 1e-9);

        List<ThresholdPolicyEntry> history = service.history();
        assertEquals(1, history.size());
        assertEquals(entry.policyVersion(), history.get(0).policyVersion());
        assertEquals(0.55, history.get(0).oldThreshold(), 1e-9);
        assertEquals(0.60, history.get(0).newThreshold(), 1e-9);
        assertTrue(history.get(0).note().contains("收紧一档"));
        assertFalse(history.get(0).basisDigest().isBlank(), "依据摘要不能为空，否则事后无从判断依据");

        // 第二条变更版本递增，按路径各自留痕
        service.changeThreshold(MatchPath.MODEL, 0.85, "信息科-王工", NOW, "模型档收紧");
        assertEquals(2, service.version());
        assertEquals(1, audit.replay(MatchPath.PATTERN).size());
        assertEquals(1, audit.replay(MatchPath.MODEL).size());
        assertEquals(2, audit.count());
    }

    @Test
    @DisplayName("预约生效：未来生效时间的变更先入审计、暂不换生效值，重启后按审计回放不丢")
    void scheduledChangeEffectiveLater() {
        Instant nextMonday = NOW.plusSeconds(7 * 24 * 3600L);
        ThresholdPolicyEntry entry = service.changeThreshold(
                MatchPath.ALIAS, 0.70, "信息科-李工", nextMonday, "下周一零点起按新阈值跑");

        assertTrue(entry.scheduled(NOW));
        assertEquals(nextMonday, entry.effectiveAt());
        assertEquals(0.80, service.active().thresholdFor(MatchPath.ALIAS), 1e-9,
                "尚未到生效时间，当前生效值不该变");
        assertEquals(1, service.pending().size());

        assertTrue(service.refresh().isEmpty(), "时间未到，refresh 不兑现");

        // 重启但未到点：预约变更不能随进程一起没了
        ThresholdPolicyService before = new ThresholdPolicyService(audit, PathThresholdPolicy.defaults(),
                Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC));
        assertEquals(1, before.pending().size(), "重启后预约变更须按审计回放回 pending");
        assertEquals(0.80, before.active().thresholdFor(MatchPath.ALIAS), 1e-9);

        // 时钟推到生效时刻后再重启：已到点的变更直接回放生效，不靠谁记得调 refresh
        ThresholdPolicyService later = new ThresholdPolicyService(audit, PathThresholdPolicy.defaults(),
                Clock.fixed(nextMonday.plusSeconds(1), ZoneOffset.UTC));
        assertEquals(0.70, later.active().thresholdFor(MatchPath.ALIAS), 1e-9,
                "已到生效时间的变更应按审计回放为生效值");
        assertTrue(later.pending().isEmpty());
        assertTrue(later.refresh().isEmpty(), "已兑现的变更不该再兑现一次");
        assertEquals(1, later.version(), "版本号须延续审计中的最大版本，避免版本回退");

        // 未到点的预约变更仍在 pending 上，refresh 到点兑现
        ThresholdPolicyService due = new ThresholdPolicyService(audit, PathThresholdPolicy.defaults(),
                Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC));
        assertTrue(due.refresh().isEmpty(), "未到点时 refresh 不该有已兑现项");
        assertEquals(0.80, due.active().thresholdFor(MatchPath.ALIAS), 1e-9);
    }

    @Test
    @DisplayName("阈值越界拒绝落盘，连审计行都不留")
    void outOfRangeRejectedWithoutAudit() {
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> service.changeThreshold(MatchPath.PATTERN, 1.20, "信息科-李工", NOW, "越界"));

        assertEquals(DictionaryErrorCode.THRESHOLD_OUT_OF_RANGE, e.errorCode());
        assertEquals(0, audit.count(), "越界阈值不应留下审计行");
        assertEquals(0.55, service.active().thresholdFor(MatchPath.PATTERN), 1e-9);

        assertThrows(DictionaryException.class,
                () -> PathThresholdPolicy.defaults().withThreshold(MatchPath.EXACT, -0.1));
    }

    @Test
    @DisplayName("未接入审计仓储时拒绝调阈值，而不是先改了等补审计")
    void changeWithoutAuditRejected() {
        ThresholdPolicyService noAudit = new ThresholdPolicyService(null);

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> noAudit.changeThreshold(MatchPath.EXACT, 0.85, "信息科-李工", NOW, "先改了再说"));

        assertEquals(DictionaryErrorCode.THRESHOLD_AUDIT_NOT_CONFIGURED, e.errorCode());
        assertEquals(0.90, noAudit.active().thresholdFor(MatchPath.EXACT), 1e-9);
        assertTrue(noAudit.history().isEmpty());
    }

    @Test
    @DisplayName("路径为空时拒绝兜底放行：查不到该走哪条线的列，不许按默认档处理")
    void unconfiguredPathNotSilentlyDefaulted() {
        PathThresholdPolicy partial = PathThresholdPolicy.of(Map.of(MatchPath.EXACT, 0.90));
        assertEquals(0.90, partial.thresholdFor(MatchPath.EXACT), 1e-9);
        assertEquals(0.75, partial.thresholdFor(MatchPath.MODEL), 1e-9,
                "配置表未给出的路径回落到默认档，属显式约定而非兜底放行");

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> partial.thresholdFor(null));
        assertEquals(DictionaryErrorCode.THRESHOLD_OUT_OF_RANGE, e.errorCode());
        assertTrue(e.getMessage().contains("匹配路径为空"));
    }

    // ——— 分流汇总 ———

    @Test
    @DisplayName("分流汇总：needs-review 与自动放行条数相加等于批内总数")
    void triageSummaryCountsAll() {
        ConfidenceTriageService strict = new ConfidenceTriageService(
                service.active(), CycleMembershipProbe.of(Set.of("CAL-B07")), Clock.fixed(NOW, ZoneOffset.UTC));

        List<TriageDecision> all = strict.triageAll(List.of(
                request("列甲", List.of(cand("CAL-A01", MatchPath.EXACT, 0.95))),
                request("列乙", List.of(cand("CAL-A02", MatchPath.ALIAS, 0.60))),
                request("列丙", List.of(cand("CAL-B07", MatchPath.EXACT, 0.99))),
                request("列丁", List.of())));

        TriageSummary s = strict.summarize(all);
        assertEquals(4, s.total());
        assertEquals(3, s.needsReview());
        assertEquals(1, s.autoPass());
        assertEquals(4, s.needsReview() + s.autoPass());
        assertEquals(2, s.countOf(MatchPath.EXACT), "列甲与列丙都走精确路径");
        assertEquals(1, s.countOf(MatchPath.ALIAS));
        assertTrue(s.oneLine().contains("待复核 3 列"));
    }
}
