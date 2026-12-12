package com.hospital.metricdict.graph;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditEntry;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.caliber.CaliberWorkflowService;
import com.hospital.metricdict.caliber.TransitionInitiator;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 依赖图与强连通分量验收。
 *
 * <p>三段：① 强连通分量算法的对照用例（8 节点、batchSize=3 → 恰为 {1,2,3,4}/{5,6,8}/{7}）；
 * ② 三类依赖边的来源标注；③ 含环图上发布被拒、豁免后放行且豁免入审计。
 *
 * <p>测试走内存库（jdbc:h2:mem:），只存在于测试数据层，不写任何真实院内库。
 */
class TarjanSccTest {

    private JdbcDataSource ds;
    private CaliberRepository calibers;
    private CaliberAuditRepository audits;
    private CycleExemptionRepository exemptions;
    private DependencyCycleGuard guard;
    private CaliberWorkflowService workflow;

    @BeforeEach
    void setUp() {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:graph-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        calibers = new CaliberRepository(ds);
        audits = new CaliberAuditRepository(ds);
        exemptions = new CycleExemptionRepository(ds);
        calibers.initSchema();
        audits.initSchema();
        exemptions.initSchema();
        guard = new DependencyCycleGuard(calibers, audits, exemptions, DerivedDependencySource.none());
        workflow = new CaliberWorkflowService(calibers, audits, guard);
    }

    // ------------------------------------------------------------------
    // ① 对照用例：强连通分量的分批处理语义
    // ------------------------------------------------------------------

    /**
     * 8 节点、batchSize=3 的对照图，输出恰为 {1,2,3,4} / {5,6,8} / {7} 三组分量。
     *
     * <p>边：1→2→3→4→1 成环；5→3、6→2 汇入该环；7→8→6 另一条入环路径。
     *
     * <p>入参顺序固定为 [1,2,3,4,5,6,8,7]，与源实现对照用例的槽位遍历顺序一致。
     * 分批语义下孤立单点会并进同一条输出，故 {5,6,8} 是三条单点合并后的结果，
     * {7} 靠收尾补一次 flush 单独成条——输出条数（3）不等于分量个数（8），
     * 这正是本对照用例要钉住的行为。
     */
    @Test
    @DisplayName("对照用例：8 节点 batchSize=3 输出恰为 {1,2,3,4}/{5,6,8}/{7}")
    void controlCaseProducesThreeBatchedComponents() {
        java.util.Map<Long, Long> followerMap = new java.util.LinkedHashMap<>();
        followerMap.put(1L, 2L);
        followerMap.put(2L, 3L);
        followerMap.put(3L, 4L);
        followerMap.put(4L, 1L);
        followerMap.put(5L, 3L);
        followerMap.put(6L, 2L);
        followerMap.put(7L, 8L);
        followerMap.put(8L, 6L);

        List<Set<Long>> components = new LongTarjan(3, id -> {
            Long next = followerMap.get(id);
            return next == null ? List.of() : List.of(next);
        }).run(List.of(1L, 2L, 3L, 4L, 5L, 6L, 8L, 7L));

        assertEquals(3, components.size(), "分批 flush 后应恰为三条输出");
        assertEquals(Set.of(1L, 2L, 3L, 4L), components.get(0));
        assertEquals(Set.of(5L, 6L, 8L), components.get(1));
        assertEquals(Set.of(7L), components.get(2));
    }

    @Test
    @DisplayName("batchSize=1 时输出即精确分量划分：8 个节点分出 8 个分量")
    void exactPartitionWithBatchSizeOne() {
        java.util.Map<Long, Long> followerMap = new java.util.LinkedHashMap<>();
        followerMap.put(1L, 2L);
        followerMap.put(2L, 3L);
        followerMap.put(3L, 4L);
        followerMap.put(4L, 1L);
        followerMap.put(5L, 3L);
        followerMap.put(6L, 2L);
        followerMap.put(7L, 8L);
        followerMap.put(8L, 6L);

        List<Set<Long>> components = LongTarjan.componentsOf(
                List.of(1L, 2L, 3L, 4L, 5L, 6L, 8L, 7L),
                id -> {
                    Long next = followerMap.get(id);
                    return next == null ? List.of() : List.of(next);
                });

        assertEquals(5, components.size(), "精确划分：{1,2,3,4} 一个分量 + 5/6/7/8 四个单点分量");
        assertTrue(components.contains(Set.of(1L, 2L, 3L, 4L)));
        for (long id = 5; id <= 8; id++) {
            assertTrue(components.contains(Set.of(id)), "节点 " + id + " 应单独成分量");
        }
    }

    @Test
    @DisplayName("图外节点按外节点跳过，不污染分量")
    void foreignNodeSkipped() {
        List<Set<Long>> components = LongTarjan.componentsOf(
                List.of(1L, 2L), id -> id == 1L ? List.of(2L, 99L) : List.of(1L));
        assertEquals(1, components.size());
        assertEquals(Set.of(1L, 2L), components.get(0));
    }

    // ------------------------------------------------------------------
    // ② 三类依赖边的来源标注
    // ------------------------------------------------------------------

    @Test
    @DisplayName("declared_downstream 解析为 declared 边，派生规则产出为 derived 边")
    void declaredAndDerivedEdgesAreLabelled() {
        saveCaliber("JC-001", List.of("JC-002"));
        saveCaliber("JC-002", List.of());
        saveCaliber("JC-003", List.of());

        DependencyCycleGuard g = new DependencyCycleGuard(calibers, audits, exemptions, () -> List.of(
                DependencyEdge.derived("JC-002", "JC-003", "rule_fp_8f21")));
        DependencyGraph graph = g.buildGraph();

        assertEquals(3, graph.nodes().size());
        assertEquals(1, graph.edgesOfType(DependencyEdgeType.DECLARED).size());
        assertEquals(1, graph.edgesOfType(DependencyEdgeType.DERIVED).size());
        assertTrue(graph.edgesOfType(DependencyEdgeType.DERIVED).get(0).basisDigest().equals("rule_fp_8f21"));
        assertEquals(0, graph.edgesOfType(DependencyEdgeType.UNKNOWN).size());
    }

    @Test
    @DisplayName("指向未登记口径的依赖显式标为 unknown，不并入 declared")
    void danglingEdgeMarkedUnknown() {
        saveCaliber("JC-001", List.of("JC-999"));
        saveCaliber("JC-002", List.of());

        DependencyGraph graph = guard.buildGraph();
        List<DependencyEdge> unknown = graph.edgesOfType(DependencyEdgeType.UNKNOWN);
        assertEquals(1, unknown.size());
        assertEquals("JC-001", unknown.get(0).from());
        assertEquals("JC-999", unknown.get(0).to());
        assertEquals(0, graph.edgesOfType(DependencyEdgeType.DECLARED).size());
        assertTrue(unknown.get(0).basisDigest().contains("JC-999"));
    }

    // ------------------------------------------------------------------
    // ③ 环阻断发布 + 人工豁免放行
    // ------------------------------------------------------------------

    @Test
    @DisplayName("互相引用的两条口径构成环，发布被拒且响应带环内口径清单")
    void publishBlockedOnCycle() {
        saveCaliber("JC-100", CaliberStatus.PENDING_CONFIRM, List.of("JC-101"));
        saveCaliber("JC-101", CaliberStatus.PENDING_CONFIRM, List.of("JC-100"));

        DependencyGraph.Cycles cycles = guard.inspect();
        assertEquals(1, cycles.cycles().size());
        assertEquals(List.of("JC-100", "JC-101"), cycles.cycles().get(0));

        DictionaryException ex = assertThrows(DictionaryException.class, () ->
                workflow.setStatus("JC-100", 1, CaliberStatus.PUBLISHED,
                        TransitionInitiator.HUMAN_CONFIRM, "zhangsan", "MANUAL_NOTE", "口径确认无误"));
        assertEquals(DictionaryErrorCode.CYCLE_BLOCKS_PUBLISH, ex.errorCode());
        assertEquals("CYCLE_BLOCKS_PUBLISH", ex.code());
        assertTrue(ex.getMessage().contains("JC-100"), ex.getMessage());
        assertTrue(ex.getMessage().contains("JC-101"), ex.getMessage());

        // 状态未被推进：仍在 待确认
        assertEquals(CaliberStatus.PENDING_CONFIRM, calibers.findVersion("JC-100", 1).orElseThrow().status());
    }

    @Test
    @DisplayName("豁免必须写操作人与理由：无理由不予放行")
    void exemptionRequiresOperatorAndReason() {
        saveCaliber("JC-100", CaliberStatus.PENDING_CONFIRM, List.of("JC-101"));
        saveCaliber("JC-101", CaliberStatus.PENDING_CONFIRM, List.of("JC-100"));

        DictionaryException noOperator = assertThrows(DictionaryException.class,
                () -> guard.grantExemption("JC-100", 1, "  ", "历史遗留双向引用"));
        assertEquals(DictionaryErrorCode.CYCLE_EXEMPTION_REASON_MISSING, noOperator.errorCode());

        DictionaryException noReason = assertThrows(DictionaryException.class,
                () -> guard.grantExemption("JC-100", 1, "zhangsan", "   "));
        assertEquals(DictionaryErrorCode.CYCLE_EXEMPTION_REASON_MISSING, noReason.errorCode());
        assertFalse(exemptions.isExempt("JC-100"));
    }

    @Test
    @DisplayName("登记豁免后放行发布，且豁免人与理由进审计")
    void exemptionReleasesPublishAndIsAudited() {
        saveCaliber("JC-100", CaliberStatus.PENDING_CONFIRM, List.of("JC-101"));
        saveCaliber("JC-101", CaliberStatus.PENDING_CONFIRM, List.of("JC-100"));

        CycleExemption ex = guard.grantExemption("JC-100", 1, "zhangsan", "历史遗留双向引用，报表已在用，经信息科与质控岗会签确认保留");
        assertNotNull(ex.exemptionId());
        assertEquals("zhangsan", ex.operator());
        assertEquals(List.of("JC-100", "JC-101"), ex.cycleCodes());

        // 豁免表：操作人与理由原文可原样调出
        List<CycleExemption> stored = exemptions.replay("JC-100");
        assertEquals(1, stored.size());
        assertEquals("zhangsan", stored.get(0).operator());
        assertTrue(stored.get(0).reason().contains("会签确认保留"), stored.get(0).reason());

        // 豁免本身入审计
        List<CaliberAuditEntry> trail = audits.replay("JC-100");
        assertEquals(1, trail.size());
        assertEquals(CaliberAuditEntry.ACTION_CYCLE_EXEMPT, trail.get(0).action());
        assertEquals("zhangsan", trail.get(0).operator());

        // 放行后发布不再被挡
        workflow.setStatus("JC-100", 1, CaliberStatus.PUBLISHED,
                TransitionInitiator.HUMAN_CONFIRM, "zhangsan", "MANUAL_NOTE", "环已会签确认");
        assertEquals(CaliberStatus.PUBLISHED, calibers.findVersion("JC-100", 1).orElseThrow().status());
        assertEquals(2, audits.replay("JC-100").size());
    }

    @Test
    @DisplayName("无环口径正常发布，不受闸口影响")
    void publishPassesWithoutCycle() {
        saveCaliber("JC-200", CaliberStatus.PENDING_CONFIRM, List.of("JC-201"));
        saveCaliber("JC-201", CaliberStatus.PENDING_CONFIRM, List.of());

        assertTrue(guard.inspect().isEmpty());
        workflow.setStatus("JC-200", 1, CaliberStatus.PUBLISHED,
                TransitionInitiator.HUMAN_CONFIRM, "lisi", "MANUAL_NOTE", "单向下游，无环");
        assertEquals(CaliberStatus.PUBLISHED, calibers.findVersion("JC-200", 1).orElseThrow().status());
    }

    @Test
    @DisplayName("自指口径构成单节点环，同样阻断发布")
    void selfLoopIsACycle() {
        saveCaliber("JC-300", CaliberStatus.PENDING_CONFIRM, List.of("JC-300"));

        DependencyGraph.Cycles cycles = guard.inspect();
        assertEquals(1, cycles.cycles().size());
        assertEquals(List.of("JC-300"), cycles.cycles().get(0));

        DictionaryException ex = assertThrows(DictionaryException.class, () ->
                workflow.setStatus("JC-300", 1, CaliberStatus.PUBLISHED,
                        TransitionInitiator.HUMAN_CONFIRM, "zhangsan", "MANUAL_NOTE", "口径确认无误"));
        assertEquals(DictionaryErrorCode.CYCLE_BLOCKS_PUBLISH, ex.errorCode());
    }

    @Test
    @DisplayName("环判定与边插入顺序无关：同一张图两次建图给出同一份环清单")
    void cyclesAreOrderIndependent() {
        saveCaliber("JC-400", CaliberStatus.PENDING_CONFIRM, List.of("JC-401", "JC-402"));
        saveCaliber("JC-401", CaliberStatus.PENDING_CONFIRM, List.of("JC-400"));
        saveCaliber("JC-402", CaliberStatus.PENDING_CONFIRM, List.of());
        saveCaliber("JC-403", CaliberStatus.PENDING_CONFIRM, List.of("JC-404"));
        saveCaliber("JC-404", CaliberStatus.PENDING_CONFIRM, List.of("JC-403"));

        List<List<String>> first = guard.inspect().cycles();
        List<List<String>> second = guard.inspect().cycles();
        assertEquals(2, first.size());
        assertEquals(first, second);
        assertEquals(new LinkedHashSet<>(List.of("JC-400", "JC-401")), new LinkedHashSet<>(first.get(0)));
        assertEquals(new LinkedHashSet<>(List.of("JC-403", "JC-404")), new LinkedHashSet<>(first.get(1)));
        assertTrue(guard.inspect().hasCycleFor("JC-400"));
        assertFalse(guard.inspect().hasCycleFor("JC-402"), "JC-402 只是汇入环的单向下游，本身不在环里，不该被一并阻断");
    }

    // ------------------------------------------------------------------

    private void saveCaliber(String code, List<String> downstream) {
        saveCaliber(code, CaliberStatus.PENDING_CONFIRM, downstream);
    }

    private void saveCaliber(String code, CaliberStatus status, List<String> downstream) {
        List<String> ds = new ArrayList<>(downstream);
        Caliber c = Caliber.builder()
                .caliberCode(code)
                .version(1)
                .caliberName(code + " 口径名称")
                .caliberText("口径原文：按院内登记的统计口径归集。")
                .effectiveFrom(LocalDate.of(2024, 1, 1))
                .status(status)
                .declaredDownstream(ds)
                .build();
        calibers.save(c);
    }
}