package com.hospital.metricdict.mapping;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.integration.FhirTerminologyOperations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨系统口径对齐的验收用例：已发布 ConceptMap 只读匹配 + {@code $translate} 现场翻译。
 *
 * <p>四条断言对应四件不能含糊的事：
 *
 * <ol>
 *   <li>草稿 / 待确认 ConceptMap <b>不参与</b>匹配——制品层就看不见，不是靠调用方自觉；</li>
 *   <li>{@code $translate} 返回 2 条 Coding 时候选集<b>增补 2 条</b>且带 {@code source=translate}；</li>
 *   <li>{@code total=0} 时该列判<b>未判定</b>并附原因码，<b>不是</b>「无映射」；</li>
 *   <li>同一列命中多条已发布口径时判<b>冲突</b>并转人工确认，系统不自动择一。</li>
 * </ol>
 *
 * <p>本用例不连任何真实系统：{@code $translate} 的对端是协议兼容替身（脱敏夹具），
 * 验证的是请求构造与出参归一化；真实端点需配 {@code TERMINOLOGY_BASE_URL} /
 * {@code TERMINOLOGY_TOKEN} 后实连，替身不构成最终对接面。
 */
class ConceptMapAlignmentTest {

    private static final String VIEW = "v_fee_detail_sample";
    private static final String BATCH = "<示例批次A>";
    private static final String BASE = "https://terminology.hospital.example/fhir/R4";
    private static final String MAP_ID = "cm-vendor-fee-001";

    private ConceptMapStore store;
    private List<Caliber> calibers;

    @BeforeEach
    void setUp() {
        calibers = List.of(
                caliber("MT-OP-FEE-0140", "门诊收入金额", CaliberStatus.PUBLISHED),
                caliber("MT-OP-FEE-0141", "门诊退款金额", CaliberStatus.PUBLISHED),
                caliber("MT-LEGACY-FEE-0099", "门诊旧口径金额", CaliberStatus.RETIRED));
        store = new ConceptMapStore()
                .save(ConceptMapStore.of("cm-draft-001", "vendor-fee", ConceptMapStatus.DRAFT,
                        Map.of("住院费用合计", "MT-OP-FEE-0140")))
                .save(ConceptMapStore.of("cm-pending-001", "vendor-fee", ConceptMapStatus.PENDING_CONFIRM,
                        Map.of("门诊退款合计", "MT-OP-FEE-0141")))
                .save(ConceptMapStore.of(MAP_ID, "vendor-fee", ConceptMapStatus.PUBLISHED,
                        Map.of("门诊收入合计（元）", "MT-OP-FEE-0140")));
    }

    // ------------------------------------------------------------------ 1. 可见性

    @Test
    @DisplayName("草稿与待确认 ConceptMap 不参与匹配：已发布 1 份、隐藏 2 份，且隐藏内容查不到口径")
    void draftAndPendingMapsAreInvisibleToMatching() {
        assertEquals(3, store.totalCount());
        assertEquals(1, store.visibleCount(), "只有已发布制品对匹配可见");

        ConceptMapAlignmentService svc = offlineService();
        assertEquals(1, svc.visibleConceptMapCount(), "服务层看到的也只有 1 份已发布制品");
        assertEquals(2, svc.hiddenConceptMapCount(), "草稿 + 待确认两份制品必须被排除");

        assertTrue(store.findPublished("cm-draft-001").isEmpty(), "草稿制品不得出现在匹配查询结果里");
        assertTrue(store.findPublished("cm-pending-001").isEmpty(), "待确认制品不得出现在匹配查询结果里");
        assertTrue(store.findPublished(MAP_ID).isPresent(), "已发布制品应当可见");
        assertTrue(store.findRaw("cm-draft-001").isPresent(), "草稿制品仍应能被界面读出来给人工复核");

        // 草稿里的对照关系即便真实存在，也一个字都不许漏进候选集
        ColumnAlignment draftLeak = svc.alignOne(column(1, "住院费用合计"), Set.of());
        assertTrue(draftLeak.candidates().isEmpty(),
                "草稿制品的对照关系不得进入候选集，实际得到 " + draftLeak.candidates());
        assertEquals(AlignmentVerdict.NO_HIT, draftLeak.verdict());

        ColumnAlignment pendingLeak = svc.alignOne(column(2, "门诊退款合计"), Set.of());
        assertTrue(pendingLeak.candidates().isEmpty(), "待确认制品的对照关系同样不得进入候选集");
        assertEquals(AlignmentVerdict.NO_HIT, pendingLeak.verdict());
    }

    // -------------------------------------------------- 2. $translate 归一化并入候选集

    @Test
    @DisplayName("$translate 替身返回 2 条 Coding：候选集增补 2 条且带 source=translate")
    void translateAddsCandidatesWithSourceMarker() {
        String body = translateBody(2,
                coding("MT-OP-FEE-0140", "门诊收入金额", "equivalent"),
                coding("MT-OP-FEE-0141", "门诊退款金额", "relatedto"));
        ConceptMapAlignmentService svc = translatingService(stubReturning(body));

        ExportColumn col = column(1, "出院结算总额");   // 已发布制品里没有这一列
        ColumnAlignment r = svc.alignOne(col, Set.of());

        assertEquals(2, r.candidates().size(), "两条 Coding 应原样增补进候选集，实际 " + r.candidates());
        assertEquals(2, r.translateCandidateCount(), "两条都应带 source=translate 标记");
        assertEquals(AlignmentSource.TRANSLATE.key(), r.candidates().get(0).sourceKey());
        assertTrue(r.candidates().stream().allMatch(AlignedCandidate::fromTranslate), "来源应全部是 translate");
        assertTrue(r.candidates().stream().anyMatch(c -> "MT-OP-FEE-0140".equals(c.caliberCode())));
        assertTrue(r.candidates().stream().anyMatch(c -> "MT-OP-FEE-0141".equals(c.caliberCode())));

        // equivalence 必须落到不同置信度：equivalent 0.95 / relatedto 0.70
        assertEquals(0.95, confidenceOf(r, "MT-OP-FEE-0140"), 1e-9);
        assertEquals(0.70, confidenceOf(r, "MT-OP-FEE-0141"), 1e-9);

        // 两条不同口径 = 冲突，不自动择一
        assertEquals(2, r.distinctCaliberCount());
        assertEquals(AlignmentVerdict.CONFLICT, r.verdict());
        assertNull(r.best(), "冲突时系统不自动择一，best 必须留空");
        assertTrue(r.needsHuman());
        assertTrue(r.detail().contains("MT-OP-FEE-0140") && r.detail().contains("MT-OP-FEE-0141"),
                "冲突说明必须列出两条口径编码：" + r.detail());
    }

    @Test
    @DisplayName("已发布映射与 $translate 命中同一口径时合并为一条，同分保留已发布制品来源")
    void publishedMapAndTranslateDedupeOnSameCaliber() {
        String body = translateBody(1, coding("MT-OP-FEE-0140", "门诊收入金额", "equivalent"));
        ConceptMapAlignmentService svc = translatingService(stubReturning(body));

        ExportColumn col = column(1, "门诊收入合计（元）");   // 已发布制品正好覆盖这一列
        ColumnAlignment r = svc.alignOne(col, Set.of());

        assertEquals(1, r.candidates().size(), "同一口径两条来路应合并成一条，实际 " + r.candidates());
        assertEquals(1, r.distinctCaliberCount());
        assertEquals(AlignmentVerdict.MATCHED, r.verdict());
        assertTrue(r.bindable());
        assertNotNull(r.best());
        assertEquals("MT-OP-FEE-0140", r.best().caliberCode());
        assertEquals(0.95, r.best().confidence(), 1e-9);
        assertFalse(r.candidates().get(0).fromTranslate(),
                "两条同为 0.95 时保留先到的已发布制品来源，不把制品证据冒充成现场翻译");
        assertEquals(MAP_ID, r.candidates().get(0).conceptMapId());
    }

    @Test
    @DisplayName("$translate 返回 relatedto（0.70）过阈值，unmatched（0.40）不过阈值转人工")
    void equivalenceMapsToConfidenceAndGatesThreshold() {
        ConceptMapAlignmentService related = translatingService(
                stubReturning(translateBody(1, coding("MT-OP-FEE-0140", "门诊收入金额", "relatedto"))));
        ColumnAlignment matched = related.alignOne(column(1, "结算总额A"), Set.of());
        assertEquals(AlignmentVerdict.MATCHED, matched.verdict(),
                "relatedto 归一化为 0.70，高于 0.55 阈值，可进待确认草稿");
        assertFalse(matched.needsHuman());

        ConceptMapAlignmentService unmatched = translatingService(
                stubReturning(translateBody(1, coding("MT-OP-FEE-0140", "门诊收入金额", "unmatched"))));
        ColumnAlignment weak = unmatched.alignOne(column(1, "结算总额A"), Set.of());
        assertEquals(AlignmentVerdict.BELOW_THRESHOLD, weak.verdict(),
                "unmatched 归一化为 0.40，低于 0.55 阈值，不得自动挂载");
        assertFalse(weak.bindable());
        assertNotNull(weak.best(), "低阈值仍要保留最近候选，让人看见差在哪");
        assertEquals(UnmappedReason.BELOW_THRESHOLD, weak.toUnmappedColumn().reason());
    }

    @Test
    @DisplayName("$translate 请求按 FHIR R4 构造：POST {base}/ConceptMap/[id]/$translate，四参数齐全")
    void translateRequestMatchesFhirR4Contract() {
        List<String> urls = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        FhirTerminologyOperations.Transport recording = (url, body, headers) -> {
            urls.add(url);
            bodies.add(body);
            return new FhirTerminologyOperations.Response(200,
                    translateBody(1, coding("MT-OP-FEE-0140", "门诊收入金额", "equivalent")));
        };
        translatingService(recording).alignOne(column(1, "出院结算总额"), Set.of());

        assertEquals(1, urls.size());
        assertTrue(urls.get(0).endsWith("/ConceptMap/cm-vendor-fee-001/$translate"),
                "端点应为 {base}/ConceptMap/[id]/$translate，实际 " + urls.get(0));
        String req = bodies.get(0);
        assertTrue(req.contains("\"resourceType\":\"Parameters\""), "请求体须为 Parameters：" + req);
        assertTrue(req.contains("\"valueString\":\"vendor-fee\""), "缺 system 就无法确定翻译起点：" + req);
        assertTrue(req.contains("\"valueString\":\"hospital-metric\""), "缺 targetSystem 就无法确定落点：" + req);
        assertTrue(req.contains("\"valueString\":\"出院结算总额\""), "待翻译 code 应原样带上：" + req);
        assertTrue(req.contains("\"valueString\":\"code-to-concept\""), "mode 须显式带上：" + req);
    }

    // -------------------------------------------------------------- 3. 未判定 ≠ 无映射

    @Test
    @DisplayName("$translate 返回 total=0：该列判未判定并附原因码，不得当作无映射")
    void totalZeroMarksColumnUndecided() {
        ConceptMapAlignmentService svc = translatingService(stubReturning(translateBody(0)));

        ExportColumn col = column(1, "出院结算总额");
        ColumnAlignment r = svc.alignOne(col, Set.of());

        assertEquals(AlignmentVerdict.UNDECIDED, r.verdict(), "total=0 必须判未判定");
        assertEquals(DictionaryErrorCode.TERMS_EMPTY_RESULT.name(), r.reasonCode());
        assertTrue(r.detail().contains("total=0"), "说明里要写清对端回了什么：" + r.detail());
        assertTrue(r.candidates().isEmpty());
        assertFalse(r.bindable(), "未判定不得产出绑定");
        assertTrue(r.needsHuman(), "未判定必须等人处理，不能悄悄放过");

        UnmappedColumn u = r.toUnmappedColumn();
        assertEquals(UnmappedReason.UNDECIDED, u.reason());
        assertFalse(u.reason().decided(), "未判定不算已判定，下游必须停下等重取");
        assertTrue(u.detail().contains(DictionaryErrorCode.TERMS_EMPTY_RESULT.name()),
                "清单条目要带上原因码给人看：" + u.detail());

        // 与「确实无命中」严格分开：这是本用例最要紧的一条
        ColumnAlignment realNoHit = offlineService().alignOne(column(1, "出院结算总额"), Set.of());
        assertEquals(AlignmentVerdict.NO_HIT, realNoHit.verdict(), "查了且确实没结果才是无命中");
        assertEquals(UnmappedReason.NO_HIT, realNoHit.toUnmappedColumn().reason());
        assertTrue(realNoHit.toUnmappedColumn().reason().decided(),
                "无命中允许下游认定该列无需口径，未判定不允许");
    }

    @Test
    @DisplayName("对端不可达 / 未配置 / 结构不合：分别标未判定，原因码可读且不回落到本地假码表")
    void unreachableOrNotConfiguredIsUndecidedWithReadableReason() {
        ConceptMapAlignmentService notConfigured = notConfiguredService();
        ColumnAlignment nc = notConfigured.alignOne(column(1, "出院结算总额"), Set.of());
        assertEquals(AlignmentVerdict.UNDECIDED, nc.verdict());
        assertEquals(DictionaryErrorCode.TERMS_NOT_CONFIGURED.name(), nc.reasonCode());
        assertTrue(nc.detail().contains(FhirTerminologyOperations.ENV_BASE_URL),
                "未配置的说明要指明该配哪个环境变量位：" + nc.detail());

        ColumnAlignment ur = translatingService(stubFailing()).alignOne(column(1, "出院结算总额"), Set.of());
        assertEquals(AlignmentVerdict.UNDECIDED, ur.verdict());
        assertEquals(DictionaryErrorCode.TERMS_UNREACHABLE.name(), ur.reasonCode());

        ColumnAlignment ce = translatingService(stubReturningHttp(404, "{}"))
                .alignOne(column(1, "出院结算总额"), Set.of());
        assertEquals(AlignmentVerdict.UNDECIDED, ce.verdict());
        assertEquals(DictionaryErrorCode.TERMS_CLIENT_ERROR.name(), ce.reasonCode());

        ColumnAlignment se = translatingService(stubReturningHttp(500, "{}"))
                .alignOne(column(1, "出院结算总额"), Set.of());
        assertEquals(AlignmentVerdict.UNDECIDED, se.verdict());
        assertEquals(DictionaryErrorCode.TERMS_SERVER_ERROR.name(), se.reasonCode());

        ColumnAlignment mf = translatingService(stubReturning("{\"resourceType\":\"Bundle\"}"))
                .alignOne(column(1, "出院结算总额"), Set.of());
        assertEquals(AlignmentVerdict.UNDECIDED, mf.verdict());
        assertEquals(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED.name(), mf.reasonCode());

        ColumnAlignment tm = translatingService(
                stubReturning(translateBody(3, coding("MT-OP-FEE-0140", "门诊收入金额"))))
                .alignOne(column(1, "出院结算总额"), Set.of());
        assertEquals(AlignmentVerdict.UNDECIDED, tm.verdict(),
                "total 与条数不一致是截断风险，须未判定，不得按部分结果挂载");
        assertEquals(DictionaryErrorCode.TERMS_TOTAL_MISMATCH.name(), tm.reasonCode());
        assertTrue(tm.candidates().isEmpty(), "截断结果不得进候选集");
    }

    // ------------------------------------------------------------------ 4. 冲突检测

    @Test
    @DisplayName("跨系统口径编码冲突：同一列命中多条已发布口径时转人工确认，系统不自动择一")
    void conflictingCalibersGoToHumanConfirmation() {
        store.save(ConceptMapStore.of("cm-vendor-fee-002", "vendor-emr", ConceptMapStatus.PUBLISHED,
                Map.of("门诊收入合计（元）", "MT-OP-FEE-0141")));

        ExportColumn col = column(1, "门诊收入合计（元）");
        ColumnAlignment r = offlineService().alignOne(col, Set.of());

        assertEquals(2, r.distinctCaliberCount());
        assertEquals(AlignmentVerdict.CONFLICT, r.verdict());
        assertNull(r.best(), "冲突不给 best，下游无法据此自动落绑定");
        assertFalse(r.bindable());
        // 展示用的最高分仍可给出，但要看得见这只是参考
        assertNotNull(r.topForDisplay());
        assertEquals(UnmappedReason.AMBIGUOUS, r.toUnmappedColumn().reason());
        assertTrue(r.toUnmappedColumn().nearestCaliberCode().startsWith("MT-OP-FEE-014"),
                "清单条目要给出最接近的那条供人工比对：" + r.toUnmappedColumn().nearestCaliberCode());
    }

    @Test
    @DisplayName("指向已废止口径的对照关系不参与匹配")
    void archivedCaliberIsExcluded() {
        store.save(ConceptMapStore.of("cm-vendor-fee-003", "vendor-emr", ConceptMapStatus.PUBLISHED,
                Map.of("旧口径金额", "MT-LEGACY-FEE-0099")));

        ColumnAlignment r = offlineService().alignOne(column(1, "旧口径金额"), Set.of("MT-LEGACY-FEE-0099"));
        assertEquals(AlignmentVerdict.NO_HIT, r.verdict(), "已废止口径不得再进候选集");
        assertTrue(r.candidates().isEmpty());

        // 同一份制品在废止过滤打开时命中、未打开时命中——过滤确实生效而非恒定排除
        ColumnAlignment withoutFilter = offlineService().alignOne(column(1, "旧口径金额"), Set.of());
        assertEquals(1, withoutFilter.candidates().size(), "不传废止集时该关系仍应可见：" + withoutFilter);
    }

    @Test
    @DisplayName("批量对齐：每一列都要有交代（对齐 / 未判定），无凭空消失的列")
    void everyColumnIsAccountedFor() {
        ConceptMapAlignmentService svc = translatingService(stubReturning(translateBody(0)));
        List<ExportColumn> columns = List.of(
                column(1, "门诊收入合计（元）"),   // 已发布映射命中
                column(2, "出院结算总额"));         // 对端 total=0 → 未判定

        List<ColumnAlignment> rs = svc.align(columns, calibers);
        assertEquals(columns.size(), rs.size(), "输入几列就得有几列结果，不许中途丢列");
        assertEquals(AlignmentVerdict.MATCHED, rs.get(0).verdict());
        assertEquals(AlignmentVerdict.UNDECIDED, rs.get(1).verdict());

        long bindable = rs.stream().filter(ColumnAlignment::bindable).count();
        assertEquals(1, bindable, "只有过阈值且唯一的列才产出可落库绑定");

        // 已废止口径的剔除由批量入口按 CaliberStatus.RETIRED 自动派生，无需调用方手工传集合
        ColumnAlignment derived = offlineService()
                .align(List.of(column(1, "旧口径金额")), calibers).get(0);
        assertEquals(AlignmentVerdict.NO_HIT, derived.verdict());
        assertTrue(derived.candidates().isEmpty());
    }

    // ------------------------------------------------------------------ 装配小工具

    /** 只走已发布制品、不挂 $translate 绑定：用于把「无映射」与「未判定」分开验。 */
    private ConceptMapAlignmentService offlineService() {
        return new ConceptMapAlignmentService(store,
                FhirTerminologyOperations.of(BASE, "<脱敏令牌>", null, stubReturning(translateBody(0))),
                List.of());
    }

    private ConceptMapAlignmentService translatingService(FhirTerminologyOperations.Transport transport) {
        FhirTerminologyOperations ops = FhirTerminologyOperations.of(BASE, "<脱敏令牌>", null, transport);
        return new ConceptMapAlignmentService(store, ops, List.of(
                new ConceptMapAlignmentService.TranslateBinding(
                        "vendor-fee", "hospital-metric", MAP_ID,
                        FhirTerminologyOperations.MODE_CODE_TO_CONCEPT)));
    }

    /** 端点未配置：走 {@code FhirTerminologyOperations} 的 TERMS_NOT_CONFIGURED 分支。 */
    private ConceptMapAlignmentService notConfiguredService() {
        FhirTerminologyOperations ops =
                FhirTerminologyOperations.of("", "", null, stubReturning(translateBody(1)));
        return new ConceptMapAlignmentService(store, ops, List.of(
                new ConceptMapAlignmentService.TranslateBinding(
                        "vendor-fee", "hospital-metric", MAP_ID,
                        FhirTerminologyOperations.MODE_CODE_TO_CONCEPT)));
    }

    private FhirTerminologyOperations.Transport stubReturning(String body) {
        return stubReturningHttp(200, body);
    }

    private FhirTerminologyOperations.Transport stubReturningHttp(int status, String body) {
        return (url, req, headers) -> new FhirTerminologyOperations.Response(status, body);
    }

    private FhirTerminologyOperations.Transport stubFailing() {
        return (url, req, headers) -> {
            throw new IOException("对端连接被重置（脱敏替身）");
        };
    }

    private String coding(String code, String display) {
        return coding(code, display, "equivalent");
    }

    private String coding(String code, String display, String equivalence) {
        return "{\"name\":\"return\",\"valueCoding\":{\"system\":\"hospital-metric\",\"code\":\"" + code
                + "\",\"display\":\"" + display + "\",\"equivalence\":\"" + equivalence + "\"}}";
    }

    /** 造一条 FHIR R4 {@code Parameters} 出参：0..* 条 {@code return} 加一条 {@code total}。 */
    private String translateBody(int total, String... returnCodings) {
        List<String> parts = new ArrayList<>(List.of(returnCodings));
        parts.add("{\"name\":\"total\",\"valueInteger\":" + total + "}");
        return "{\"resourceType\":\"Parameters\",\"parameter\":[" + String.join(",", parts) + "]}";
    }

    private double confidenceOf(ColumnAlignment r, String caliberCode) {
        for (AlignedCandidate c : r.candidates()) {
            if (caliberCode.equals(c.caliberCode())) {
                return c.confidence();
            }
        }
        throw new AssertionError("候选集中没有 '" + caliberCode + "'：" + r.candidates());
    }

    private ExportColumn column(int ordinal, String name) {
        return new ExportColumn(VIEW, ordinal, name, List.of("1", "2"),
                SampleNormalizer.fingerprint(List.of("1", "2")), BATCH, Instant.now());
    }

    private Caliber caliber(String code, String name, CaliberStatus status) {
        return Caliber.builder()
                .caliberCode(code)
                .version(1)
                .caliberName(name)
                .caliberText("脱敏样例口径定义")
                .effectiveFrom(LocalDate.of(2026, 1, 1))
                .status(status)
                .updatedAt(Instant.now())
                .build();
    }
}