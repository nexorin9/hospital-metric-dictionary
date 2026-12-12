package com.hospital.metricdict.impact;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.graph.CycleExemptionRepository;
import com.hospital.metricdict.graph.DependencyCycleGuard;
import com.hospital.metricdict.graph.DependencyEdge;
import com.hospital.metricdict.graph.DependencyEdgeType;
import com.hospital.metricdict.graph.DerivedDependencySource;
import com.hospital.metricdict.rule.DerivedEdgeSet;
import com.hospital.metricdict.rule.RuleFingerprint;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 变更影响清单验收。
 *
 * <p>三段：① 改一条现行口径后清单含直接下游与二级下游，且登记声明与派生规则两类边分列、
 * 派生边各带规则指纹与规则说明；② 含环图上的条目带 inCycle=true 并引用发布闸口的同一阻断结论；
 * ③ 导出表格的数据行数与清单条目数一致。
 *
 * <p>测试走内存库（jdbc:h2:mem:），只存在于测试数据层，不写任何真实院内库。
 */
class ImpactListTest {

    private JdbcDataSource ds;
    private CaliberRepository calibers;
    private DependencyCycleGuard guard;

    /** 本轮派生规则产出的边与规则名，供规则指纹查表用。 */
    private List<DerivedEdgeSet> ruleSets;

    @BeforeEach
    void setUp() {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:impact-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        calibers = new CaliberRepository(ds);
        calibers.initSchema();
        new CaliberAuditRepository(ds).initSchema();
        new CycleExemptionRepository(ds).initSchema();
        ruleSets = new ArrayList<>();
        guard = new DependencyCycleGuard(calibers, new CaliberAuditRepository(ds),
                new CycleExemptionRepository(ds), derivedSource());
    }

    // ------------------------------------------------------------------
    // ① 两级下游 + 两类边分列
    // ------------------------------------------------------------------

    /**
     * 样例依赖图：
     *
     * <pre>
     *   JC-001 ──declared──▶ JC-002 ──declared──▶ JC-003
     *      └────derived(fp_a)──▶ JC-004 ──derived(fp_b)──▶ JC-003
     * </pre>
     *
     * <p>改 JC-001 前要看的清单：直接下游 JC-002（登记声明）、JC-004（规则 alpha 跑出）；
     * 二级下游 JC-003（经 JC-002 登记声明）。JC-003 虽经两条路径可达，但只要看它的口径编码，
     * 故跨层级去重后只留最近的一级；JC-003 与 JC-004 同为派生规则产出，各带指纹与规则名。
     */
    @Test
    @DisplayName("改一条现行口径后，清单含两级下游且登记声明与派生规则两类边分列、派生边带规则指纹")
    void twoLevelsAndTwoEdgeKindsAreSeparated() {
        saveCaliber("JC-001", List.of("JC-002"));
        saveCaliber("JC-002", List.of("JC-003"));
        saveCaliber("JC-003", List.of());
        saveCaliber("JC-004", List.of());

        ruleSets.add(new DerivedEdgeSet("alpha_derived.sql",
                RuleFingerprint.sha1("alpha source"),
                List.of(DependencyEdge.derived("JC-001", "JC-004", RuleFingerprint.sha1("alpha source")))));
        ruleSets.add(new DerivedEdgeSet("beta_derived.sql",
                RuleFingerprint.sha1("beta source"),
                List.of(DependencyEdge.derived("JC-004", "JC-003", RuleFingerprint.sha1("beta source")))));

        ImpactList list = service().impactOf("JC-001");

        assertEquals("JC-001", list.caliberCode());
        assertEquals(List.of("JC-002", "JC-004"), List.copyOf(list.directDownstreamCodes()));
        assertEquals(List.of("JC-003"), List.copyOf(list.secondDownstreamCodes()));

        assertEquals(2, list.declared().size(), "登记声明边单独一栏");
        assertEquals(2, list.derived().size(), "派生规则产出边单独一栏");
        assertTrue(list.unknown().isEmpty(), "本图无来源不明的边");

        ImpactEntry declaredSecond = list.declared().stream().filter(ImpactEntry::isSecondLevel).findFirst().orElseThrow();
        assertEquals("JC-003", declaredSecond.caliberCode());
        assertEquals("JC-002", declaredSecond.upstreamCode());
        assertTrue(declaredSecond.sourceNote().contains("declared_downstream"), "登记声明边须写明出处字段");
        assertEquals("", declaredSecond.ruleFingerprint(), "非派生边不带规则指纹");

        ImpactEntry derivedDirect = list.derived().stream().filter(ImpactEntry::isDirect).findFirst().orElseThrow();
        assertEquals("JC-004", derivedDirect.caliberCode());
        assertEquals(DependencyEdgeType.DERIVED, derivedDirect.edgeType());
        assertEquals(RuleFingerprint.sha1("alpha source"), derivedDirect.ruleFingerprint());
        assertTrue(derivedDirect.sourceNote().contains("alpha_derived.sql"),
                "派生边须带规则文件名：" + derivedDirect.sourceNote());
        assertEquals(2, list.ruleFingerprints().size(), "两条派生边分别留下各自规则的指纹");
    }

    /**
     * 层级标签直接进表头，评审的人不看代码也知道哪一列是「近一层」、哪一列是「远一层」。
     */
    @Test
    @DisplayName("清单按层级标注：直接下游与二级下游各有中文层级标签")
    void levelsCarryChineseLabels() {
        saveCaliber("JC-001", List.of("JC-002"));
        saveCaliber("JC-002", List.of("JC-003"));
        saveCaliber("JC-003", List.of());

        ImpactList list = service().impactOf("JC-001");

        assertEquals("直接下游", list.directEntries().get(0).levelLabel());
        assertEquals("二级下游", list.secondEntries().get(0).levelLabel());
        assertTrue(list.directEntries().get(0).isDirect());
        assertTrue(list.secondEntries().get(0).isSecondLevel());
    }

    /**
     * 指向未登记口径的登记边不静默丢弃：它单列成「来源不明」一栏，
     * 否则清单看着齐整，实际上少了一条真存在的依赖。
     */
    @Test
    @DisplayName("指向未登记口径的依赖边单列为来源不明，不混入登记声明栏、也不被丢弃")
    void unknownEdgesAreKeptInTheirOwnColumn() {
        saveCaliber("JC-001", List.of("JC-777"));
        saveCaliber("JC-002", List.of());

        ImpactList list = service().impactOf("JC-001");

        assertEquals(1, list.unknown().size());
        assertTrue(list.declared().isEmpty());
        ImpactEntry unknown = list.unknown().get(0);
        assertEquals("JC-777", unknown.caliberCode());
        assertEquals(ImpactEntry.NAME_UNREGISTERED, unknown.caliberName(), "未登记口径给占位名而非空串");
        assertTrue(unknown.sourceNote().contains("JC-777"), unknown.sourceNote());
    }

    // ------------------------------------------------------------------
    // ② 环内标注与阻断结论引用
    // ------------------------------------------------------------------

    /**
     * JC-100 ↔ JC-101 成环，JC-100 还直接登记了下游 JC-102。
     * 改 JC-100 的清单里 JC-101 必须被标成环内，并带上发布闸口给出的同一条阻断结论——
     * 评审的人不用再点进发布页确认一次「这个环到底能不能放行」。
     */
    @Test
    @DisplayName("环内下游口径在清单中单独标注，并携带 id 10 发布闸口的阻断结论引用")
    void cycleDownstreamIsFlaggedWithGateConclusion() {
        saveCaliber("JC-100", List.of("JC-101", "JC-102"));
        saveCaliber("JC-101", List.of("JC-100"));
        saveCaliber("JC-102", List.of());

        ImpactList list = service().impactOf("JC-100");

        assertTrue(list.hasInCycleDownstream());
        ImpactEntry inCycle = list.inCycleEntries().stream()
                .filter(e -> "JC-101".equals(e.caliberCode()))
                .findFirst().orElseThrow();
        assertTrue(inCycle.inCycle());
        assertTrue(inCycle.cycleCodes().contains("JC-100"), inCycle.cycleText());
        assertTrue(inCycle.cycleText().contains("→"), "环内口径清单给人看的是一条路径：" + inCycle.cycleText());
        assertTrue(inCycle.blockConclusion().contains(DictionaryErrorCode.CYCLE_BLOCKS_PUBLISH.name()),
                "阻断结论须引用发布闸口的同一错误码：" + inCycle.blockConclusion());
        assertTrue(inCycle.blockConclusion().contains(DictionaryErrorCode.CYCLE_BLOCKS_PUBLISH.defaultMessage()),
                inCycle.blockConclusion());

        ImpactEntry outOfCycle = list.entries().stream()
                .filter(e -> "JC-102".equals(e.caliberCode()))
                .findFirst().orElseThrow();
        assertFalse(outOfCycle.inCycle(), "JC-102 只是汇入环的邻居，本身不在环里，不该一并标注");
        assertEquals("", outOfCycle.blockConclusion());

        assertTrue(list.originInCycle(), "被改动口径 JC-100 本身就在环里，这一条也要看得见");
        assertTrue(list.originCycleCodes().contains("JC-101"));
    }

    // ------------------------------------------------------------------
    // ③ 导出表格
    // ------------------------------------------------------------------

    /**
     * 导出的 CSV 数据行数必须与清单条目数一一对应：评审时是照着行一条条核的，
     * 少导或多导一行，这个清单就不能作为核对依据。
     */
    @Test
    @DisplayName("导出表格：每条清单条目占一行数据行，表头与各列逐列可读")
    void exportedRowsMatchListEntries(@TempDir Path dir) throws IOException {
        saveCaliber("JC-001", List.of("JC-002"));
        saveCaliber("JC-002", List.of("JC-003"));
        saveCaliber("JC-003", List.of());
        ruleSets.add(new DerivedEdgeSet("alpha_derived.sql", RuleFingerprint.sha1("alpha source"),
                List.of(DependencyEdge.derived("JC-001", "JC-004", RuleFingerprint.sha1("alpha source")))));
        saveCaliber("JC-004", List.of());

        ImpactList list = service().impactOf("JC-001");
        assertEquals(3, list.size());

        Path target = service().exportCsv(list, dir.resolve(ImpactListExporter.suggestFileName(list)));
        assertTrue(Files.exists(target));

        List<String> lines = Files.readAllLines(target, StandardCharsets.UTF_8);
        String header = lines.get(0);
        assertTrue(header.startsWith(ImpactListExporter.UTF8_BOM), "带 BOM，Windows 版 Excel 双击才不乱码");
        assertTrue(header.contains("受影响口径编码"));
        assertTrue(header.contains("边类型"));
        assertTrue(header.contains("规则指纹"));
        assertTrue(header.contains("是否环内"));
        assertTrue(header.contains("阻断结论"));

        List<String> dataRows = lines.subList(1, lines.size());
        assertEquals(list.size(), dataRows.size(), "导出文件数据行数须与清单条目数一致");
        assertEquals(ImpactListExporter.dataRowCount(list), dataRows.size());
        assertTrue(dataRows.stream().anyMatch(r -> r.contains("JC-002") && r.contains("登记声明")));
        assertTrue(dataRows.stream().anyMatch(r -> r.contains("JC-004") && r.contains("alpha_derived.sql")));
        assertTrue(dataRows.stream().anyMatch(r -> r.contains("二级下游") && r.contains("JC-003")));
    }

    /**
     * 阻断结论里把环内口径用「, 」逐个列出，字段内含半角逗号；不加引号转义，
     * 靠这条逗号就会被 Excel 当成新的一列、把一条清单拆成两行——行数对不上，核对就没法做。
     */
    @Test
    @DisplayName("导出表格：字段内含半角逗号时按引号转义，行数不因转义而变化")
    void quotingKeepsRowCount(@TempDir Path dir) throws IOException {
        saveCaliber("JC-100", List.of("JC-101", "JC-102"));
        saveCaliber("JC-101", List.of("JC-100"));
        saveCaliber("JC-102", List.of());

        ImpactList list = service().impactOf("JC-100");
        assertEquals(2, list.size());
        Path target = service().exportCsv(list, dir.resolve("impact.csv"));

        String csv = Files.readString(target, StandardCharsets.UTF_8);
        assertTrue(csv.contains("\""), "含半角逗号的字段应带引号：" + csv);
        assertEquals(list.size() + 1, csv.lines().count(), "含表头在内共 size+1 行");

        List<String> dataRows = Files.readAllLines(target, StandardCharsets.UTF_8).subList(1, 3);
        assertTrue(dataRows.get(0).contains("JC-101") && dataRows.get(0).endsWith("\""),
                "环内那一行的阻断结论是带逗号的长句，须被引号整体包住：" + dataRows.get(0));
    }

    // ------------------------------------------------------------------
    // ④ 找不到口径
    // ------------------------------------------------------------------

    /**
     * 字典里没有的编码不给出空清单：空清单会被读成「改这条不影响任何人」，
     * 比报错更危险。
     */
    @Test
    @DisplayName("口径编码不在字典中时直接报错，不返回会被误读为「无影响」的空清单")
    void unknownCaliberRaises() {
        saveCaliber("JC-001", List.of());

        DictionaryException e = assertThrows(DictionaryException.class,
                () -> service().impactOf("JC-NOPE"));
        assertEquals(DictionaryErrorCode.CALIBER_NOT_FOUND, e.errorCode());
        assertNotNull(e.getMessage());

        DictionaryException blank = assertThrows(DictionaryException.class,
                () -> service().impactOf("  "));
        assertEquals(DictionaryErrorCode.CALIBER_NOT_FOUND, blank.errorCode());
    }

    // ------------------------------------------------------------------

    private ChangeImpactService service() {
        return new ChangeImpactService(calibers, guard, RuleNoteLookup.ofRuleSets(ruleSets));
    }

    /** 派生依赖口：本轮跑出的规则边。 */
    private DerivedDependencySource derivedSource() {
        return () -> ruleSets.stream()
                .flatMap(set -> set.edges().stream())
                .toList();
    }

    private void saveCaliber(String code, List<String> downstream) {
        Caliber c = Caliber.builder()
                .caliberCode(code)
                .version(1)
                .caliberName(code + " 口径名称")
                .caliberText("口径原文：按院内登记的统计口径归集。")
                .effectiveFrom(LocalDate.of(2024, 1, 1))
                .status(CaliberStatus.PENDING_CONFIRM)
                .declaredDownstream(new ArrayList<>(downstream))
                .build();
        calibers.save(c);
    }
}