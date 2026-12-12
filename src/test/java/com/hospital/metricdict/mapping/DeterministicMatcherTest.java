package com.hospital.metricdict.mapping;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 确定性列挂载的验收用例：20 列脱敏样例表头，逐列都要有交代。
 *
 * <p>核心断言只有一句：<b>没有任何一列被「差不多先挂着」静默归类。</b>
 * 每列要么过阈值挂上口径（附可核对理由），要么进挂不上清单并标明原因，
 * 不允许出现第三条路——拿最相近的一条凑数。
 *
 * <p>本用例不连任何真实系统：口径与样例列均为内存脱敏样例，
 * 跨系统对照制品为进程内内存态，均不构成最终对接面。
 */
class DeterministicMatcherTest {

    private static final String VIEW = "v_fee_detail_sample";
    private static final String BATCH = "<示例批次A>";

    private DeterministicMatcher matcher;
    private List<Caliber> calibers;

    @BeforeEach
    void setUp() {
        AliasTable alias = new AliasTable()
                .put("次均住院费用", "MT-IN-COST-002")
                .put("门诊收入", "MT-OUT-REVENUE-004");
        matcher = new DeterministicMatcher(alias);
        calibers = sampleCalibers();
    }

    // ------------------------------------------------------------ 主用例

    @Test
    @DisplayName("20 列脱敏样例表头：每列要么挂上口径、要么进挂不上清单，没有静默兜底归类")
    void everyColumnIsAccountedFor() {
        List<ExportColumn> columns = sampleColumns();
        assertEquals(20, columns.size(), "样例表头应为 20 列");

        MatchReport report = matcher.matchView(VIEW, columns, calibers);

        assertEquals(20, report.totalColumns());
        assertEquals(20, report.matched().size() + report.unmapped().size(),
                "每一列都必须有交代：挂上或进挂不上清单，不许凭空消失");

        // 两个清单互不相交
        Set<String> matchedTriples = new HashSet<>();
        report.matched().forEach(r -> matchedTriples.add(r.triple()));
        report.unmapped().forEach(u -> assertFalse(matchedTriples.contains(u.triple()),
                "列 '" + u.triple() + "' 同时出现在挂上与挂不上清单里"));

        // 挂上的列：置信度必须过阈值，且理由非空（复核的人只看这句话）
        for (ColumnMatchResult r : report.matched()) {
            assertTrue(r.mapped(), "挂上清单里的列必须有 best 候选");
            assertNotNull(r.best());
            assertTrue(r.confidence() >= report.threshold(),
                    "列 '" + r.triple() + "' 置信度 " + r.confidence() + " 低于阈值，不该出现在挂上清单");
            assertFalse(r.best().reason().isBlank(), "候选必须写明凭什么命中，供人工复核");
        }

        // 挂不上的列：原因只能是三种之一，且不得产出任何绑定候选
        Set<UnmappedReason> reasons = new HashSet<>();
        for (UnmappedColumn u : report.unmapped()) {
            reasons.add(u.reason());
            assertNotNull(u.reason(), "挂不上的列必须标明原因");
            assertFalse(u.detail().isBlank(), "挂不上的列必须写明差在哪");
        }
        assertTrue(reasons.contains(UnmappedReason.NO_HIT), "样例里应存在四条路径全未命中的列");
        assertTrue(reasons.contains(UnmappedReason.BELOW_THRESHOLD), "样例里应存在命中但不够格的列");
        assertTrue(reasons.contains(UnmappedReason.AMBIGUOUS), "样例里应存在并列最高分需人工择一的列");
    }

    @Test
    @DisplayName("不做最近邻兜底：低于阈值的最高分候选绝不自动升格为挂载")
    void noNearestNeighbourFallback() {
        List<ExportColumn> columns = sampleColumns();
        MatchReport report = matcher.matchView(VIEW, columns, calibers);

        // 挂不上的列里可以保留「最接近的一条」给人看，但它带不出任何 ColumnMatchResult
        for (UnmappedColumn u : report.unmapped()) {
            assertTrue(u.nearestConfidence() < report.threshold()
                            || u.reason() == UnmappedReason.AMBIGUOUS,
                    "列 '" + u.triple() + "' 的最近邻置信度 " + u.nearestConfidence()
                            + " 若已过阈值就不该落在挂不上清单（除非是并列最高分待择一）");
            boolean appearsAsMatched = report.matched().stream()
                    .anyMatch(m -> m.triple().equals(u.triple()));
            assertFalse(appearsAsMatched, "挂不上的列不得同时产出挂载结果：" + u.triple());
        }

        // 提阈值的反向验证：阈值拉到 0.99 后，原本挂上的列必须全部退回挂不上清单，
        // 且退回的原因是「有候选但过不了闸」，而不是「压根没候选」——
        // 这正是区分「阈值挡住了」与「根本没匹配上」的关键。
        Set<String> matchedAtDefault = new HashSet<>();
        report.matched().forEach(r -> matchedAtDefault.add(r.triple()));

        DeterministicMatcher strict = new DeterministicMatcher(matcher.aliasTable(), 0.99);
        MatchReport strictReport = strict.matchView(VIEW, sampleColumns(), calibers);
        assertTrue(strictReport.matched().isEmpty(),
                "阈值 0.99 下不应有任何列过闸，实际挂上 " + strictReport.matched().size() + " 列");
        assertEquals(20, strictReport.unmapped().size());
        for (String triple : matchedAtDefault) {
            UnmappedColumn u = strictReport.unmapped().stream()
                    .filter(x -> x.triple().equals(triple))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("列 '" + triple + "' 在高阈值下从挂上清单消失了"));
            assertEquals(UnmappedReason.BELOW_THRESHOLD, u.reason(),
                    "列 '" + triple + "' 在高阈值下应因过不了闸而退回挂不上清单");
        }
    }

    @Test
    @DisplayName("精确 / 别名 / 模式 三条路径各自命中，置信度依次降低")
    void threeDeterministicPaths() {
        List<ExportColumn> columns = sampleColumns();

        // 精确：列名与口径名逐字一致
        MatchCandidate exact = bestOf(matcher, columns, "门诊收入金额");
        assertEquals(MatchPath.EXACT, exact.path());
        assertEquals(0.95, exact.confidence(), 1e-9);
        assertEquals("MT-OUT-REVENUE-004", exact.caliberCode());

        // 别名：院内已确认的另一种叫法
        MatchCandidate alias = bestOf(matcher, columns, "次均住院费用");
        assertEquals(MatchPath.ALIAS, alias.path());
        assertEquals(0.80, alias.confidence(), 1e-9);
        assertEquals("MT-IN-COST-002", alias.caliberCode());

        // 模式：单位一致 + 字符类型一致，基础分 0.40 加到 0.75
        MatchCandidate pattern = bestOf(matcher, columns, "血红蛋白含量(g/l)");
        assertEquals(MatchPath.PATTERN, pattern.path());
        assertEquals(0.75, pattern.confidence(), 1e-9);
        assertEquals("MT-LAB-HGB-003", pattern.caliberCode());
        assertTrue(pattern.reason().contains("单位一致"), "模式命中理由须写明加分来源：" + pattern.reason());
    }

    @Test
    @DisplayName("并列最高分不替人选：两条口径同分时进挂不上清单等人工择一")
    void tieGoesToHuman() {
        List<ExportColumn> columns = sampleColumns();
        MatchReport report = matcher.matchView(VIEW, columns, calibers);

        UnmappedColumn ambiguous = report.unmapped().stream()
                .filter(u -> u.column().colName().equals("阳性率(%)"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("列 '阳性率(%)' 应当因并列最高分进入挂不上清单"));

        assertEquals(UnmappedReason.AMBIGUOUS, ambiguous.reason());
        assertTrue(ambiguous.nearestConfidence() >= report.threshold(),
                "并列最高分本身是过闸的，只是不唯一");
        assertTrue(ambiguous.detail().contains("人工择一"));

        List<MatchCandidate> cands = matcher.candidatesFor(column(1, "阳性率(%)"), calibers);
        assertEquals(2, cands.size(), "应同时看到检验阳性率与细菌阳性率两条同分候选");
        assertEquals(0.75, cands.get(0).confidence(), 1e-9);
        assertEquals(0.75, cands.get(1).confidence(), 1e-9);
    }

    @Test
    @DisplayName("已废止口径不作为任何路径的挂载目标")
    void retiredCaliberNeverMatches() {
        List<Caliber> withRetired = new ArrayList<>(calibers);
        withRetired.add(caliber("MT-LEGACY-VISIT-099", "门诊诊疗人次", CaliberStatus.RETIRED,
                "旧版门诊人次统计口径，已废止"));

        MatchReport report = matcher.matchView(VIEW, sampleColumns(), withRetired);
        for (ColumnMatchResult r : report.matched()) {
            for (MatchCandidate c : r.candidates()) {
                assertFalse("MT-LEGACY-VISIT-099".equals(c.caliberCode()),
                        "已废止口径不得出现在候选里：" + r.triple());
            }
        }
    }

    // ------------------------------------------------------------ ConceptMap

    @Test
    @DisplayName("跨系统对照：只有已发布制品可参与匹配，草稿与待确认被显式排除")
    void onlyPublishedConceptMapsAreVisible() {
        ConceptMapStore store = new ConceptMapStore()
                .save(ConceptMapStore.of("CM-DRAFT-001", "his_old", ConceptMapStatus.DRAFT,
                        Map.of("医保结算金额", "MT-OUT-REVENUE-004")))
                .save(ConceptMapStore.of("CM-PENDING-001", "lis_old", ConceptMapStatus.PENDING_CONFIRM,
                        Map.of("住院结算金额", "MT-OUT-REVENUE-004")))
                .save(ConceptMapStore.of("CM-PUB-001", "his_new", ConceptMapStatus.PUBLISHED,
                        Map.of("门诊结算金额", "MT-OUT-REVENUE-004")));

        assertEquals(3, store.totalCount(), "三份制品都已登记");
        assertEquals(1, store.visibleCount(), "只有已发布制品对匹配查询可见");

        assertTrue(store.findPublished("CM-PUB-001").isPresent());
        assertTrue(store.findPublished("CM-DRAFT-001").isEmpty(), "草稿制品不得被匹配查询读到");
        assertTrue(store.findPublished("CM-PENDING-001").isEmpty(), "待确认制品不得被匹配查询读到");
        assertTrue(store.findRaw("CM-DRAFT-001").isPresent(), "草稿仍应可被界面列出供人工复核");

        // 草稿里的对照关系，一个候选都不许产生
        List<ExportColumn> draftCol = List.of(column(1, "医保结算金额"));
        assertTrue(store.translate(draftCol, calibers).isEmpty(),
                "草稿制品不得产出任何挂载候选");
        assertTrue(store.translate(List.of(column(2, "住院结算金额")), calibers).isEmpty(),
                "待确认制品不得产出任何挂载候选");

        // 已发布制品才产出候选
        List<MatchCandidate> published = store.translate(List.of(column(3, "门诊结算金额")), calibers);
        assertEquals(1, published.size());
        assertEquals(MatchPath.CONCEPT_MAP, published.get(0).path());
        assertEquals(0.95, published.get(0).confidence(), 1e-9);
        assertEquals("MT-OUT-REVENUE-004", published.get(0).caliberCode());

        // 端到端：草稿列进挂不上清单，已发布列挂上口径
        MatchReport report = matcher.matchView("v_settle_sample",
                List.of(column(1, "医保结算金额"), column(2, "门诊结算金额")), calibers, store);
        assertEquals(2, report.totalColumns());
        assertEquals(1, report.matched().size());
        assertEquals(MatchPath.CONCEPT_MAP, report.matched().get(0).best().path());
        assertEquals(1, report.unmapped().size());
        assertEquals(UnmappedReason.NO_HIT, report.unmapped().get(0).reason(),
                "草稿制品名下的列应当四条路径全无候选");

        // 已发布制品指向已废止口径时，同样不产出候选
        ConceptMapStore staleStore = new ConceptMapStore().save(ConceptMapStore.of(
                "CM-PUB-STALE", "his_old", ConceptMapStatus.PUBLISHED,
                Map.of("门诊结算金额", "MT-LEGACY-VISIT-099")));
        assertTrue(staleStore.translate(List.of(column(1, "门诊结算金额")), withRetiredCaliber()).isEmpty(),
                "已发布制品也不得把列挂到已废止口径上");
    }

    @Test
    @DisplayName("列名归一化：全半角、大小写、下划线与常见分隔符差异不影响挂载")
    void normalizationIsAppliedBeforeMatching() {
        ExportColumn fullWidth = new ExportColumn(VIEW, 1, "门诊收入金额（元）",
                List.of("120.00"), SampleNormalizer.fingerprint(List.of("120.00")), BATCH, Instant.now());
        ExportColumn underscored = new ExportColumn(VIEW, 2, "门诊收入_金额",
                List.of("120.00"), SampleNormalizer.fingerprint(List.of("120.00")), BATCH, Instant.now());

        // 下划线只是噪声：去掉后与口径名逐字一致，走精确路径
        List<MatchCandidate> exact = matcher.candidatesFor(underscored, calibers);
        assertFalse(exact.isEmpty());
        assertEquals(MatchPath.EXACT, exact.get(0).path());
        assertEquals("MT-OUT-REVENUE-004", exact.get(0).caliberCode());

        // 全半角括号也是噪声：归一化后不再是精确同名，退到模式路径，仍须挂到同一条口径
        List<MatchCandidate> pattern = matcher.candidatesFor(fullWidth, calibers);
        assertFalse(pattern.isEmpty(), "归一化后应能命中口径：" + fullWidth.colName());
        assertEquals("MT-OUT-REVENUE-004", pattern.get(0).caliberCode(), "列名：" + fullWidth.colName());
        assertTrue(pattern.get(0).confidence() >= matcher.threshold(),
                "去噪后不应掉到阈值以下：" + pattern.get(0).confidence());

        // 归一化本身的行为也可直接断言
        assertEquals("门诊收入 金额", ColumnNameNormalizer.display("门诊收入_金额"));
        // 括号本身是噪声，但括号里的「元」是单位线索，归一化刻意留住它给模式路径用
        assertEquals("门诊收入金额 元", ColumnNameNormalizer.display("门诊收入金额（元）"));
        assertEquals("门诊收入金额元", ColumnNameNormalizer.key("门诊收入金额（元）"));
        assertEquals(ColumnNameNormalizer.key("门诊收入金额（元）"),
                ColumnNameNormalizer.key("（门诊收入金额）元"),
                "全半角括号写法不同，匹配键应一致");
    }

    @Test
    @DisplayName("候选置信度越界直接报错，不允许把 1.2 这种值悄悄写进挂载记录")
    void confidenceMustStayInRange() {
        DictionaryException ex = assertThrows(DictionaryException.class,
                () -> new MatchCandidate("MT-X", "越界口径", MatchPath.PATTERN, 1.2, "置信度越界"));
        assertEquals(DictionaryErrorCode.INVALID_FIELD, ex.errorCode());
        assertEquals("INVALID_FIELD", ex.code());
    }

    @Test
    @DisplayName("阈值配置非法直接报错，不接受 1.2 这种阈值")
    void thresholdMustBeAProbability() {
        assertThrows(IllegalArgumentException.class,
                () -> new DeterministicMatcher(new AliasTable(), 1.2));
        assertThrows(IllegalArgumentException.class,
                () -> new DeterministicMatcher(new AliasTable(), -0.1));
    }

    // ------------------------------------------------------------ 夹具

    private MatchCandidate bestOf(DeterministicMatcher m, List<ExportColumn> columns, String colName) {
        ExportColumn col = columns.stream()
                .filter(c -> c.colName().equals(colName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("样例表头里没有列 '" + colName + "'"));
        List<MatchCandidate> cands = m.candidatesFor(col, calibers);
        assertFalse(cands.isEmpty(), "列 '" + colName + "' 应有候选");
        return cands.get(0);
    }

    private ExportColumn column(int ordinal, String name) {
        return new ExportColumn(VIEW, ordinal, name, List.of("1", "2"),
                SampleNormalizer.fingerprint(List.of("1", "2")), BATCH, Instant.now());
    }

    private List<Caliber> withRetiredCaliber() {
        List<Caliber> all = new ArrayList<>(calibers);
        all.add(caliber("MT-LEGACY-VISIT-099", "门诊诊疗人次", CaliberStatus.RETIRED,
                "旧版门诊人次统计口径，已废止"));
        return all;
    }

    /** 8 条院内现行口径 + 1 条已废止口径（用于验证废止不被挂载）。 */
    private static List<Caliber> sampleCalibers() {
        List<Caliber> list = new ArrayList<>();
        list.add(caliber("MT-OUT-DIAG-001", "门诊诊断人次统计口径", CaliberStatus.PUBLISHED,
                "按挂号有效状态去重后的门诊诊断人次统计，统计日期以挂号当日为准"));
        list.add(caliber("MT-IN-COST-002", "住院次均费用", CaliberStatus.PUBLISHED,
                "住院费用合计除以出院人次，单位：元"));
        list.add(caliber("MT-LAB-HGB-003", "血清血红蛋白浓度", CaliberStatus.PUBLISHED,
                "血红蛋白测定结果，单位：g/L"));
        list.add(caliber("MT-OUT-REVENUE-004", "门诊收入金额", CaliberStatus.PUBLISHED,
                "门诊收费金额合计，按日归集，单位：元"));
        list.add(caliber("MT-OUT-COST-RATE-005", "门诊次均费用环比", CaliberStatus.PUBLISHED,
                "门诊次均费用的环比变化率，单位：%"));
        list.add(caliber("MT-OUT-VISIT-006", "门诊诊疗人次", CaliberStatus.PUBLISHED,
                "按门诊诊疗记录去重后的诊疗人次统计，统计日期以就诊当日为准"));
        list.add(caliber("MT-LAB-POS-007", "检验阳性率", CaliberStatus.PUBLISHED,
                "检验项目阳性例数占比，单位：%"));
        list.add(caliber("MT-BAC-POS-008", "细菌阳性率", CaliberStatus.PUBLISHED,
                "细菌培养阳性例数占比，单位：%"));
        list.add(caliber("MT-LEGACY-VISIT-009", "门诊挂号人次", CaliberStatus.RETIRED,
                "旧版门诊挂号人次统计口径，已废止"));
        return list;
    }

    private static Caliber caliber(String code, String name, CaliberStatus status, String text) {
        return Caliber.builder()
                .caliberCode(code)
                .version(1)
                .caliberName(name)
                .parentCode(null)
                .caliberText(text)
                .effectiveFrom(LocalDate.of(2024, 1, 1))
                .effectiveTo(null)
                .prevVersion(null)
                .status(status)
                .declaredDownstream(List.of("<示例下游报表A>"))
                .updatedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .build();
    }

    /** 20 列脱敏样例表头：列名 + 一组安全样例值（无身份证号、无手机号形态）。 */
    private static List<ExportColumn> sampleColumns() {
        String[][] spec = {
                {"门诊诊断人次统计口径", "120", "136"},
                {"门诊收入金额", "12500.00", "13100.50"},
                {"血清血红蛋白浓度", "138", "142"},
                {"门诊次均费用环比", "3.2", "-1.8"},
                {"门诊诊疗人次", "204", "233"},
                {"次均住院费用", "9800.00", "10250.00"},
                {"血红蛋白(g/l)", "138", "142"},
                {"住院次均费用(元)", "9800.00", "10250.00"},
                {"门诊挂号人次", "240", "261"},
                {"科室代码", "01", "02"},
                {"备注说明", "无", "补录"},
                {"阳性率(%)", "8.5", "9.1"},
                {"患者年龄", "45", "62"},
                {"检验项目编码", "A01", "B02"},
                {"科室名称", "内科", "外科"},
                {"门诊收入金额(元)", "12500.00", "13100.50"},
                {"入出院日期", "2026-03-01", "2026-03-08"},
                {"床位数", "42", "45"},
                {"血红蛋白含量(g/l)", "138", "142"},
                {"医生工号", "D0012", "D0034"},
        };
        List<ExportColumn> out = new ArrayList<>();
        for (int i = 0; i < spec.length; i++) {
            List<String> samples = List.of(spec[i][1], spec[i][2]);
            out.add(new ExportColumn(VIEW, i + 1, spec[i][0], samples,
                    SampleNormalizer.fingerprint(samples), BATCH, Instant.now()));
        }
        return out;
    }
}