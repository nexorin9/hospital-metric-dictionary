package com.hospital.metricdict.mapping;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.metrics.Metrics;
import com.hospital.metricdict.metrics.RuntimeMetricKey;
import com.hospital.metricdict.mapping.SignatureExtractor.CaliberView;
import com.hospital.metricdict.mapping.SignatureExtractor.Signature;
import com.hospital.metricdict.mapping.SignatureExtractor.TimeWindow;
import com.hospital.metricdict.mapping.SignatureExtractor.ValueKind;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 确定性列挂载引擎（核心模块③）。
 *
 * <p>四条路径，置信度从高到低：
 * <ol>
 *   <li><b>精确</b> 0.95 —— 列名归一化后与口径名/口径编码逐字相等；</li>
 *   <li><b>已发布映射</b> 0.95 —— 跨系统字段对照制品，且制品必须已发布；</li>
 *   <li><b>别名</b> 0.80 —— 命中院内人工维护的别名词条；</li>
 *   <li><b>模式</b> 0.40 起 —— 字符重叠过闸后，按单位/时间窗/字符类型是否一致加分，封顶 0.90。</li>
 * </ol>
 *
 * <p><b>本引擎最重要的一条约束：不做最近邻兜底。</b>
 * 所有路径都跑完仍不足以过阈值的列，一律进 {@link MatchReport#unmapped()}，
 * 标上「四条路径均未命中」「命中但低于置信度阈值」「多条口径并列最高分」三者之一。
 * 它不会拿「最像的那条」硬挂上去——统计口径字典里一个猜出来的映射，
 * 会顺着口径展开一路影响后面每一版报表数字，而且没人查得出是哪一步猜的。
 *
 * <p>模型路径（{@link MatchPath#MODEL}）本轮不参与打分：模型不可达时本引擎就是降级基线，
 * 也是与模型结果做对照的基线。
 */
public class DeterministicMatcher {

    /** 默认置信度阈值。模式路径得分普遍在 0.40–0.90，0.55 卡在「只有一个弱加分」之下。 */
    public static final double DEFAULT_THRESHOLD = 0.55;

    static final double PATTERN_BASE = 0.40;
    static final double UNIT_AGREE = 0.25;
    static final double WINDOW_AGREE = 0.20;
    static final double KIND_AGREE = 0.10;
    static final double PATTERN_CAP = 0.90;

    /** 字符重叠闸门：低于此值连模式候选都不给，避免「数值」对上任何带「值」的口径。 */
    public static final double LEXICAL_GATE = LexicalOverlap.GATE;

    private static final double EPS = 1e-9;

    private final AliasTable aliasTable;
    private final double threshold;
    private final Metrics metrics;

    public DeterministicMatcher(AliasTable aliasTable) {
        this(aliasTable, DEFAULT_THRESHOLD);
    }

    public DeterministicMatcher(AliasTable aliasTable, double threshold) {
        this(aliasTable, threshold, Metrics.NOOP);
    }

    public DeterministicMatcher(AliasTable aliasTable, double threshold, Metrics metrics) {
        if (threshold < 0 || threshold > 1) {
            throw new IllegalArgumentException("置信度阈值须在 [0,1]，收到 " + threshold);
        }
        this.aliasTable = aliasTable == null ? new AliasTable() : aliasTable;
        this.threshold = threshold;
        this.metrics = metrics == null ? Metrics.NOOP : metrics;
    }

    public AliasTable aliasTable() {
        return aliasTable;
    }

    public double threshold() {
        return threshold;
    }

    // ---------------------------------------------------------------- 候选

    /** 单列在字典内跑三条路径（精确/别名/模式）得到的候选，已去重并按置信度降序。 */
    public List<MatchCandidate> candidatesFor(ExportColumn column, List<Caliber> calibers) {
        String colKey = ColumnNameNormalizer.key(column.colName());
        Signature colSig = SignatureExtractor.ofColumn(column);

        Map<String, MatchCandidate> best = new LinkedHashMap<>();
        if (calibers != null) {
            for (Caliber c : calibers) {
                // 已废止口径不作为任何路径的挂载目标
                if (c == null || c.isArchived()) {
                    continue;
                }
                CaliberView view = SignatureExtractor.view(c.caliberCode(), c.caliberName(), c.caliberText());
                MatchCandidate cand = score(column, colKey, colSig, c, view);
                if (cand != null) {
                    best.merge(c.caliberCode(), cand, MatchCandidate::betterThan);
                }
            }
        }
        return sorted(best.values());
    }

    private MatchCandidate score(ExportColumn column, String colKey, Signature colSig,
                                 Caliber c, CaliberView view) {
        String nameKey = ColumnNameNormalizer.key(view.caliberName());
        String codeKey = ColumnNameNormalizer.key(view.caliberCode());

        // 路径①：精确
        if (!nameKey.isEmpty() && colKey.equals(nameKey)) {
            return new MatchCandidate(c.caliberCode(), c.caliberName(), MatchPath.EXACT,
                    MatchPath.EXACT.baseConfidence(),
                    "列名归一化后与口径名逐字一致：" + view.caliberName());
        }
        if (!codeKey.isEmpty() && colKey.equals(codeKey)) {
            return new MatchCandidate(c.caliberCode(), c.caliberName(), MatchPath.EXACT,
                    MatchPath.EXACT.baseConfidence(),
                    "列名归一化后与口径编码逐字一致：" + view.caliberCode());
        }

        // 路径③：别名（人工维护的词条，命中即认为院内已认这个叫法）
        String aliasTarget = aliasTable.lookup(colKey);
        if (!aliasTarget.isEmpty() && aliasTarget.equalsIgnoreCase(c.caliberCode())) {
            return new MatchCandidate(c.caliberCode(), c.caliberName(), MatchPath.ALIAS,
                    MatchPath.ALIAS.baseConfidence(),
                    "列名命中别名词条，指向口径 " + c.caliberCode());
        }

        // 路径④：模式匹配
        if (!LexicalOverlap.passesGate(colKey, nameKey)) {
            return null;
        }
        double overlap = LexicalOverlap.of(colKey, nameKey);
        Signature calSig = SignatureExtractor.ofCaliber(view);
        double conf = PATTERN_BASE;
        StringBuilder why = new StringBuilder("字符重叠 ").append(String.format("%.2f", overlap))
                .append(" 过闸，基础分 ").append(String.format("%.2f", PATTERN_BASE));
        if (colSig.hasUnit() && calSig.hasUnit() && colSig.unit().equals(calSig.unit())) {
            conf += UNIT_AGREE;
            why.append("；单位一致(").append(colSig.unit()).append(") +").append(String.format("%.2f", UNIT_AGREE));
        }
        if (colSig.hasWindow() && calSig.hasWindow()
                && colSig.window() != TimeWindow.NONE && calSig.window() != TimeWindow.NONE
                && colSig.window() == calSig.window()) {
            conf += WINDOW_AGREE;
            why.append("；时间窗一致(").append(colSig.window().zh()).append(") +")
                    .append(String.format("%.2f", WINDOW_AGREE));
        }
        if (colSig.kind() != ValueKind.TEXT && calSig.kind() != ValueKind.TEXT
                && colSig.kind() == calSig.kind()) {
            conf += KIND_AGREE;
            why.append("；字符类型一致(").append(colSig.kind().zh()).append(") +")
                    .append(String.format("%.2f", KIND_AGREE));
        }
        if (conf > PATTERN_CAP) {
            conf = PATTERN_CAP;
            why.append("；封顶 ").append(String.format("%.2f", PATTERN_CAP));
        }
        return new MatchCandidate(c.caliberCode(), c.caliberName(), MatchPath.PATTERN, conf, why.toString());
    }

    // ---------------------------------------------------------------- 视图挂载

    public MatchReport matchView(String viewName, List<ExportColumn> columns, List<Caliber> calibers) {
        return matchView(viewName, columns, calibers, null);
    }

    /**
     * 跑一个视图的全部列，产出「挂上的 + 挂不上的」。
     *
     * @param store 跨系统对照制品仓储，可为 null（本院内单视图匹配时不需要）。
     */
    public MatchReport matchView(String viewName, List<ExportColumn> columns,
                                 List<Caliber> calibers, ConceptMapStore store) {
        List<ColumnMatchResult> matched = new ArrayList<>();
        List<UnmappedColumn> unmapped = new ArrayList<>();
        int total = columns == null ? 0 : columns.size();

        if (columns != null) {
            for (ExportColumn col : columns) {
                // 路径②：已发布对照制品（草稿/待确认在 store 内已被挡掉）
                List<MatchCandidate> cands = new ArrayList<>(candidatesFor(col, calibers));
                if (store != null) {
                    cands.addAll(store.translate(List.of(col), calibers));
                }
                cands = dedupe(cands);
                if (cands.isEmpty()) {
                    unmapped.add(UnmappedColumn.noHit(col));
                    continue;
                }
                MatchCandidate top = cands.get(0);
                if (top.confidence() + EPS < threshold) {
                    unmapped.add(UnmappedColumn.belowThreshold(col, top, threshold));
                    continue;
                }
                MatchCandidate runnerUp = cands.size() > 1 ? cands.get(1) : null;
                if (runnerUp != null && Math.abs(runnerUp.confidence() - top.confidence()) < EPS) {
                    // 并列最高分：系统不替人选，两条都留在清单里等人择一
                    unmapped.add(UnmappedColumn.ambiguous(col, top, runnerUp.confidence()));
                    continue;
                }
                matched.add(new ColumnMatchResult(col, cands, top));
            }
        }
        MatchReport report = new MatchReport(viewName, matched, unmapped, total, threshold);
        recordHitRate(report);
        return report;
    }

    /**
     * 记本批「列挂载命中率」。
     *
     * <p>合并函数取的是<b>保留最近一批</b>（{@code (old, incoming) -> incoming}），不是累加：
     * 摘要页要回答的是「刚才这一批挂上了多少」，几批累加出来的平均值没有这个含义，
     * 而且分母（总列数）根本没参与累加，算出来的数会看着像那么回事却是错的。
     *
     * <p>只在真产出报告时记；整段包 try 是因为指标出口不该有资格把一次列匹配搞失败。
     */
    private void recordHitRate(MatchReport report) {
        try {
            int total = report.totalColumns();
            if (total <= 0) {
                // 一列都没有的批次不记：记 0% 会让「这批没数据」和「一列都没挂上」在摘要上长得一样。
                return;
            }
            double rate = (double) report.matched().size() / total;
            metrics.withMetric(RuntimeMetricKey.MAPPING_HIT_RATE.key(), rate,
                    (old, incoming) -> incoming);
        } catch (RuntimeException ex) {
            // 指标是可观测性，不是业务：不因记不上数而让一次列匹配失败。
        }
    }

    /** 同口径多路径命中时只留最高分那条；置信度相同则先出现者胜出（保证结果可复现）。 */
    private static List<MatchCandidate> dedupe(List<MatchCandidate> cands) {
        Map<String, MatchCandidate> best = new LinkedHashMap<>();
        for (MatchCandidate c : cands) {
            best.merge(c.caliberCode(), c, MatchCandidate::betterThan);
        }
        return sorted(best.values());
    }

    private static List<MatchCandidate> sorted(java.util.Collection<MatchCandidate> cands) {
        List<MatchCandidate> out = new ArrayList<>(cands);
        out.sort(Comparator.comparingDouble(MatchCandidate::confidence).reversed()
                .thenComparing(MatchCandidate::caliberCode));
        return out;
    }
}