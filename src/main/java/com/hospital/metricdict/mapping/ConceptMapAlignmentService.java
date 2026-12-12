package com.hospital.metricdict.mapping;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.integration.FhirTerminologyOperations;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 跨系统口径对齐：已发布 ConceptMap 只读匹配 + 院内术语服务 {@code $translate} 现场翻译。
 *
 * <p>两条来路合成一份候选集：
 *
 * <ol>
 *   <li><b>已发布 ConceptMap 制品</b>（{@link ConceptMapStore}）——只读，
 *       草稿与待确认制品在制品层就不可见（{@link ConceptMapStatus#readableByMatch()}），
 *       这一条有单测直接断言，不靠调用方自觉；</li>
 *   <li><b>{@code $translate} 现场翻译</b>（集成面 B）——对院内 FHIR R4 术语服务发真实
 *       {@code POST {base}/ConceptMap/[id]/$translate}，把返回的 0..* 条 {@code Coding}
 *       按 {@link CodingEquivalence} 归一化成置信度，带 {@link AlignmentSource#TRANSLATE}
 *       来源标记并入同一份候选集。</li>
 * </ol>
 *
 * <p><b>未判定不等于无映射。</b>对端不可达 / 4xx / 5xx / 返回体不合 R4 结构 /
 * {@code total} 与条数不一致 / {@code total=0} / 端点未配置——这六种一律
 * {@link AlignmentVerdict#UNDECIDED}，并带可读的 {@link DictionaryErrorCode}，
 * 交人工对端恢复后重取。只有真正「查了且确实没结果」才落 {@link AlignmentVerdict#NO_HIT}。
 * 若把两者混为一谈，一次术语服务抖动就会在字典里永久留下一个看似「本来就没有对照关系」的空口径。
 *
 * <p><b>冲突不自动择一。</b>同一列命中两条及以上不同口径编码时判
 * {@link AlignmentVerdict#CONFLICT}，{@code best} 留空；跨系统对照关系错一条，
 * 后面每一版统计口径数都跟着错，且没人查得出错在选哪条。
 *
 * <p>凭据位：{@link FhirTerminologyOperations#ENV_BASE_URL} / {@link FhirTerminologyOperations#ENV_TOKEN}，
 * 由集成层从环境变量读入，本服务不接触令牌明文，也不写日志。
 */
public class ConceptMapAlignmentService {

    /** 与确定性匹配器同档阈值：低于 0.55 不自动挂载。 */
    public static final double DEFAULT_THRESHOLD = DeterministicMatcher.DEFAULT_THRESHOLD;

    /** 一次 {@code $translate} 的绑定：来源码表 → 目标码表，用哪份 ConceptMap、什么方向。 */
    public record TranslateBinding(String sourceSystem, String targetSystem, String conceptMapId, String mode) {
        public TranslateBinding {
            if (sourceSystem == null || sourceSystem.isBlank()) {
                throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                        "$translate 绑定缺少来源码表 system，无法确定翻译起点");
            }
            if (targetSystem == null || targetSystem.isBlank()) {
                throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                        "$translate 绑定缺少目标码表 targetSystem，无法确定翻译落点");
            }
            if (conceptMapId == null || conceptMapId.isBlank()) {
                throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                        "$translate 绑定缺少 ConceptMap id，没有映射集就没有确定的源/目标码表对");
            }
            sourceSystem = sourceSystem.trim();
            targetSystem = targetSystem.trim();
            conceptMapId = conceptMapId.trim();
            mode = (mode == null || mode.isBlank())
                    ? FhirTerminologyOperations.MODE_CODE_TO_CONCEPT : mode.trim();
        }
    }

    /** 未判定原因：除错误码外还记一句人话，直接进人工确认队列的说明栏。 */
    private record Inconclusive(String reasonCode, String detail) {
    }

    private final ConceptMapStore store;
    private final FhirTerminologyOperations terms;
    private final List<TranslateBinding> bindings;
    private final double threshold;

    public ConceptMapAlignmentService(ConceptMapStore store, FhirTerminologyOperations terms,
                                     List<TranslateBinding> bindings) {
        this(store, terms, bindings, DEFAULT_THRESHOLD);
    }

    public ConceptMapAlignmentService(ConceptMapStore store, FhirTerminologyOperations terms,
                                     List<TranslateBinding> bindings, double threshold) {
        this.store = store;
        this.terms = terms;
        this.bindings = bindings == null ? List.of() : List.copyOf(bindings);
        this.threshold = threshold;
    }

    public double threshold() {
        return threshold;
    }

    /** 参与匹配的已发布制品数——断言草稿/待确认确实没进视野用。 */
    public int visibleConceptMapCount() {
        return store.visibleCount();
    }

    /** 已发布制品数减去可见数——草稿与待确认的数量，可断言它们确实被排除。 */
    public int hiddenConceptMapCount() {
        return store.totalCount() - store.visibleCount();
    }

    /**
     * 对一批报表列做跨系统口径对齐。
     *
     * @param columns  待对齐的报表明细列
     * @param calibers 院内现行口径；用于剔除已废止口径，空表表示不做这道过滤
     */
    public List<ColumnAlignment> align(List<ExportColumn> columns, List<Caliber> calibers) {
        List<ColumnAlignment> out = new ArrayList<>();
        if (columns == null) {
            return out;
        }
        Set<String> archived = archivedCodes(calibers);
        for (ExportColumn col : columns) {
            out.add(alignOne(col, archived));
        }
        return out;
    }

    /** 单列对齐。 */
    public ColumnAlignment alignOne(ExportColumn col, Set<String> archived) {
        List<AlignedCandidate> candidates = new ArrayList<>();
        candidates.addAll(publishedMapCandidates(col, archived));

        List<Inconclusive> inconclusive = new ArrayList<>();
        candidates.addAll(translateCandidates(col, archived, inconclusive));

        return decide(col, dedupe(candidates), inconclusive);
    }

    // ---------------------------------------------- 路径一：已发布 ConceptMap 只读匹配

    private List<AlignedCandidate> publishedMapCandidates(ExportColumn col, Set<String> archived) {
        List<AlignedCandidate> out = new ArrayList<>();
        for (ConceptMap map : store.listPublished()) {
            String code = map.lookup(col.colName());
            if (code.isEmpty() || archived.contains(code)) {
                continue;
            }
            MatchCandidate c = new MatchCandidate(code,
                    map.sourceSystem().isEmpty() ? map.conceptMapId() : map.sourceSystem(),
                    MatchPath.CONCEPT_MAP, MatchPath.CONCEPT_MAP.baseConfidence(),
                    "列 '" + col.colName() + "' 命中已发布对照制品 '" + map.conceptMapId() + "'");
            out.add(AlignedCandidate.fromPublishedMap(c, map.sourceSystem(), map.conceptMapId()));
        }
        return out;
    }

    // -------------------------------------- 路径二：$translate 现场翻译（集成面 B）

    private List<AlignedCandidate> translateCandidates(ExportColumn col, Set<String> archived,
                                                       List<Inconclusive> inconclusive) {
        List<AlignedCandidate> out = new ArrayList<>();
        for (TranslateBinding b : bindings) {
            FhirTerminologyOperations.TranslateResult r;
            try {
                r = terms.translate(b.conceptMapId(), b.sourceSystem(), b.targetSystem(),
                        col.colName(), b.mode());
            } catch (DictionaryException e) {
                // 对端不可用/未配置/结构不合/total 不一致：全部记为未判定原因，不静默当作无映射
                inconclusive.add(new Inconclusive(e.code(), e.getMessage()));
                continue;
            }
            if (r.total() == 0) {
                inconclusive.add(new Inconclusive(DictionaryErrorCode.TERMS_EMPTY_RESULT.name(),
                        "对端 ConceptMap '" + b.conceptMapId() + "' 对列 '" + col.colName()
                                + "' 返回 total=0，未判定是否存在对照关系（不等于无映射）"));
                continue;
            }
            for (FhirTerminologyOperations.Coding cd : r.codings()) {
                String code = cd.code() == null ? "" : cd.code().trim();
                if (code.isEmpty() || archived.contains(code)) {
                    continue;
                }
                double conf = CodingEquivalence.confidenceOf(cd.equivalence());
                MatchCandidate c = new MatchCandidate(code,
                        cd.display() == null || cd.display().isBlank() ? code : cd.display(),
                        MatchPath.CONCEPT_MAP, conf,
                        "列 '" + col.colName() + "' 经 $translate(" + b.conceptMapId() + ") 得 "
                                + cd.codingText() + "，equivalence="
                                + (cd.equivalence() == null || cd.equivalence().isBlank()
                                        ? "(对端未给)" : cd.equivalence()));
                out.add(AlignedCandidate.fromTranslate(c, cd.system() == null ? b.targetSystem() : cd.system(),
                        b.conceptMapId()));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 判定

    private ColumnAlignment decide(ExportColumn col, List<AlignedCandidate> candidates,
                                   List<Inconclusive> inconclusive) {
        if (candidates.isEmpty()) {
            if (!inconclusive.isEmpty()) {
                Inconclusive first = inconclusive.get(0);
                return ColumnAlignment.undecided(col, candidates, first.reasonCode(), first.detail(), threshold);
            }
            return ColumnAlignment.noHit(col, candidates);
        }

        int distinct = distinctCount(candidates);
        if (distinct >= 2) {
            StringBuilder d = new StringBuilder("列 '" + col.colName() + "' 命中 " + distinct
                    + " 条不同口径（");
            for (String code : distinctCodes(candidates)) {
                d.append(code).append(' ');
            }
            d.append("），跨系统口径编码冲突，转人工确认，系统不自动择一");
            return ColumnAlignment.conflict(col, candidates, d.toString().trim());
        }

        AlignedCandidate top = top(candidates);
        MatchCandidate best = top.asCandidate();
        if (!best.meets(threshold)) {
            return ColumnAlignment.belowThreshold(col, candidates, best,
                    "列 '" + col.colName() + "' 唯一候选 '" + best.caliberCode() + "' 置信度 "
                            + String.format("%.2f", best.confidence()) + " 低于阈值 "
                            + String.format("%.2f", threshold) + "，不做最近邻兜底", threshold);
        }
        return ColumnAlignment.matched(col, candidates, best, threshold);
    }

    // ------------------------------------------------------------------ 小工具

    /**
     * 同一口径经两条来路同时命中时只留一条，来源标记随之保留。
     *
     * <p>比较规则写死在这里而不是借用 {@link AlignedCandidate#betterThan(AlignedCandidate)}：
     * 那条链式比较在<b>同分</b>时会让<b>后到的</b>候选顶掉先到的，而候选入列顺序
     * （已发布制品在前、$translate 在后）不该决定证据取舍。同分时优先留<b>已发布制品</b>——
     * 它经过发布审核、有版本与责任人；{@code $translate} 是现场翻译结果，随对端版本漂移，
     * 不能盖过已评审过的证据。
     */
    private List<AlignedCandidate> dedupe(List<AlignedCandidate> candidates) {
        Map<String, AlignedCandidate> byCode = new LinkedHashMap<>();
        for (AlignedCandidate c : candidates) {
            byCode.merge(c.caliberCode(), c, ConceptMapAlignmentService::prefer);
        }
        return new ArrayList<>(byCode.values());
    }

    /** 已登记者为 incumbent。 */
    private static AlignedCandidate prefer(AlignedCandidate incumbent, AlignedCandidate incoming) {
        if (incoming.confidence() > incumbent.confidence()) {
            return incoming;
        }
        if (incumbent.confidence() > incoming.confidence()) {
            return incumbent;
        }
        return incumbent.fromTranslate() && !incoming.fromTranslate() ? incoming : incumbent;
    }

    private int distinctCount(List<AlignedCandidate> candidates) {
        return distinctCodes(candidates).size();
    }

    private Set<String> distinctCodes(List<AlignedCandidate> candidates) {
        Set<String> codes = new LinkedHashSet<>();
        for (AlignedCandidate c : candidates) {
            codes.add(c.caliberCode());
        }
        return codes;
    }

    private AlignedCandidate top(List<AlignedCandidate> candidates) {
        AlignedCandidate best = null;
        for (AlignedCandidate c : candidates) {
            best = best == null ? c : best.betterThan(c);
        }
        return best;
    }

    private Set<String> archivedCodes(List<Caliber> calibers) {
        Set<String> archived = new LinkedHashSet<>();
        if (calibers != null) {
            for (Caliber c : calibers) {
                if (c.status() != null && c.status().isArchived()) {
                    archived.add(c.caliberCode());
                }
            }
        }
        return archived;
    }
}