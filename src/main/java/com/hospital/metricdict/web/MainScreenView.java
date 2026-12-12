package com.hospital.metricdict.web;

import com.hospital.metricdict.expand.ExpandService;
import com.hospital.metricdict.mapping.ColumnMatchResult;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.policy.PathThresholdPolicy;
import com.hospital.metricdict.terms.TerminologyClient;
import com.hospital.metricdict.unmapped.UnmappedList;
import com.hospital.metricdict.unmapped.UnmappedListViewBlock;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 候选口径集主屏的视图模型：一屏之内把三片东西摆齐，且三片各自独立成片、互不混排。
 *
 * <p>三片分别是：
 * <ol>
 *   <li><b>候选口径集</b>（左侧）：每条带口径原文全文与生效期间；已废止版本单列一片，
 *       不与现行版本混排——复核的人一眼要能分清「现在按哪条算」和「以前按哪条算过」。</li>
 *   <li><b>本批列挂载结果</b>（右侧）：每列一格，置信度可见、命中路径可见；
 *       置信度低于该路径阈值时打 {@code needs-review} 标记，表示这条得由人再看一眼。</li>
 *   <li><b>挂不上的列</b>（右侧下方，独立成片）：带失败原因码，绝不与已挂载列混排。</li>
 * </ol>
 *
 * <p><b>为什么第三片不能省</b>：口径对照表每一行都是院内已认可的映射，可以直接拿去对账；
 * 清单每一行都还没结论。混排时下游导出件会把清单行也当成映射来用，
 * 「本列没有口径」这件事必须自己在界面上看得见，不能靠人从「没匹配上」四个字去猜。
 *
 * <p><b>术语服务不可达时该片给显式错误</b>：对端不可用会让一整批列变成「未判定」，
 * 这时如果把该片留白或静默隐藏，看板上就只剩「挂上了 N 列」这一句，
 * 会让人以为剩下的列已经判定为无口径。因此不可达时该片直接给错误码与未判定标记。
 *
 * <p>本类不带 Spring 依赖，便于页面渲染与后续导出件复用同一份措辞。
 */
public final class MainScreenView {

    /** 本批批次信息（屏幕最上方一条带）。 */
    public record BatchHeader(String viewName, String batchNo, String request,
                              int totalColumns, int matchedCount, int unmappedCount,
                              double threshold, String thresholdText, String registeredAt,
                              String evaluatedOn) {
    }

    /** 一条候选口径。已废止版本 {@code retired=true}，模板据此分片。 */
    public record CandidateCard(String caliberCode, int version, String caliberName,
                                String caliberText, String effectivePeriod, String status,
                                boolean retired, List<String> declaredDownstream) {
        public CandidateCard {
            declaredDownstream = List.copyOf(declaredDownstream);
        }

        /** 展示用主键，例如 {@code STAT-AVG-COST v2}。 */
        public String label() {
            return caliberCode + " v" + version;
        }
    }

    /** 一列的挂载结果：置信度 + 命中路径 + 复核标记。 */
    public record ColumnRow(String triple, int colOrdinal, String colName, String sampleShape,
                            String caliberCode, String caliberName, String pathZh,
                            double confidence, String confidenceText, String reason,
                            boolean needsReview, String reviewNote, List<String> candidatePaths) {
        public ColumnRow {
            candidatePaths = List.copyOf(candidatePaths);
        }
    }

    /**
     * 「挂不上的列」这一片。
     *
     * @param produced 本轮是否真的产出了清单；false 时页面显示「未产出」，不谎称「全部挂上」
     * @param errorCode 该片不可用时的显式错误码（术语服务不可达等），页面直接显示，不留空白
     */
    public record UnmappedShard(boolean produced, String sectionTitle, String viewName,
                                int totalColumns, int unmappedCount, boolean undecided,
                                double threshold, String headline,
                                List<UnmappedListViewBlock.ReasonCount> reasonBreakdown,
                                List<UnmappedListViewBlock.UnmappedRowView> rows,
                                String errorCode, String errorMessage) {
        public UnmappedShard {
            reasonBreakdown = reasonBreakdown == null ? List.of() : List.copyOf(reasonBreakdown);
            rows = rows == null ? List.of() : List.copyOf(rows);
            errorCode = errorCode == null ? "" : errorCode;
            errorMessage = errorMessage == null ? "" : errorMessage;
        }

        /** 该片是否有需要显式呈现的错误（未产出不算错误，未产出与错误要分开说）。 */
        public boolean hasError() {
            return !errorCode.isEmpty();
        }

        /** 未产出且无错误时的占位说明——措辞刻意与「全部挂上」区分开。 */
        public String emptyNote() {
            if (hasError()) {
                return "";
            }
            return produced && unmappedCount == 0
                    ? "本批全部列都已挂上口径，清单为空。"
                    : "本批未产出挂不上列清单（尚未跑匹配，不代表全部挂上）。";
        }
    }

    /** 一屏的全部数据。 */
    public record Screen(BatchHeader header,
                         List<CandidateCard> activeCandidates,
                         List<CandidateCard> retiredCandidates,
                         List<ColumnRow> matchedRows,
                         UnmappedShard unmapped,
                         TerminologyClient.Check terminology,
                         boolean blocked, String errorCode, String errorMessage,
                         List<String> warnings,
                         List<ExpandService.RejectedView> rejected,
                         String rulesName, String ruleFingerprint,
                         boolean requested) {
        public Screen {
            activeCandidates = List.copyOf(activeCandidates);
            retiredCandidates = List.copyOf(retiredCandidates);
            matchedRows = List.copyOf(matchedRows);
            warnings = List.copyOf(warnings);
            rejected = rejected == null ? List.of() : List.copyOf(rejected);
        }

        public int getActiveCandidateCount() {
            return activeCandidates.size();
        }

        public int getRetiredCandidateCount() {
            return retiredCandidates.size();
        }
    }

    /** 候选口径原文逐字出现过的字段名，模板与渲染用例都据此断言「原文真的渲染出来了」。 */
    public static final String CALIBER_TEXT_ANCHOR = "口径原文";

    private MainScreenView() {
    }

    /** 全默认档阈值（精确 0.90 / 别名 0.80 / 模式 0.55 / 模型 0.75）。 */
    public static Screen of(ExpandService.ExpandResult result, String viewName,
                            Optional<MatchReport> report, Optional<UnmappedList> unmappedList,
                            TerminologyClient.Check check) {
        return of(result, viewName, report, unmappedList, check, PathThresholdPolicy.defaults());
    }

    /**
     * 组装主屏。
     *
     * @param result 本轮展开结果；未提交诉求句时可为 null（页面显示「还没写诉求」）
     */
    public static Screen of(ExpandService.ExpandResult result, String viewName,
                            Optional<MatchReport> report, Optional<UnmappedList> unmappedList,
                            TerminologyClient.Check check, PathThresholdPolicy policy) {
        check = check == null ? new TerminologyClient.Check("未检查对接端点", "", false,
                "TERMS_NOT_CONFIGURED", "术语服务未配置对接端点", List.of()) : check;

        List<CandidateCard> active = new ArrayList<>();
        List<CandidateCard> retired = new ArrayList<>();
        if (result != null) {
            for (ExpandService.CaliberView c : result.candidates()) {
                CandidateCard card = new CandidateCard(c.caliberCode(), c.version(), c.caliberName(),
                        c.caliberText(), c.effectivePeriod(), c.status(),
                        "RETIRED".equals(c.status()), c.declaredDownstream());
                (card.retired() ? retired : active).add(card);
            }
        }

        List<ColumnRow> rows = new ArrayList<>();
        String batchNo = "";
        String registeredAt = "";
        MatchReport matchedReport = report.orElse(null);
        if (matchedReport != null) {
            for (ColumnMatchResult m : matchedReport.matched()) {
                MatchCandidate best = m.best();
                if (best == null) {
                    continue;
                }
                if (batchNo.isEmpty()) {
                    batchNo = nullToEmpty(m.column().batchNo());
                    registeredAt = m.column().registeredAt() == null ? "" : m.column().registeredAt().toString();
                }
                rows.add(row(m, best, policy));
            }
        }

        UnmappedShard shard = shard(viewName, unmappedList, check);
        BatchHeader header = header(viewName, batchNo, registeredAt, result, matchedReport, shard);

        return new Screen(header, active, retired, rows, shard, check,
                result != null && result.blocked(),
                result == null ? "" : result.errorCode(),
                result == null ? "" : result.errorMessage(),
                result == null ? List.of() : result.warnings(),
                result == null ? List.of() : result.rejected(),
                result == null ? "" : result.rulesName(),
                result == null ? "" : result.ruleFingerprint(),
                result != null);
    }

    private static ColumnRow row(ColumnMatchResult m, MatchCandidate best, PathThresholdPolicy policy) {
        MatchPath path = best.path();
        double threshold = policy.thresholdFor(path);
        boolean needsReview = best.confidence() < threshold;
        List<String> paths = m.candidates().stream()
                .map(c -> c.caliberCode() + "（" + c.path().zh() + " " + fmt(c.confidence()) + "）")
                .toList();
        String note = needsReview
                ? "低于「" + path.zh() + "」路径阈值 " + fmt(threshold) + "，挂上了但需人工复核"
                : "达到「" + path.zh() + "」路径阈值 " + fmt(threshold);
        return new ColumnRow(m.triple(), m.column().colOrdinal(), m.column().colName(),
                sampleShapeOf(m), best.caliberCode(), best.caliberName(), path.zh(),
                best.confidence(), fmt(best.confidence()), best.reason(),
                needsReview, note, paths);
    }

    /** 样例只留形态摘要（条数与最大长度），不带样例原文。 */
    private static String sampleShapeOf(ColumnMatchResult m) {
        int n = m.column().sampleValues().size();
        if (n == 0) {
            return "无样例";
        }
        int maxLen = m.column().sampleValues().stream()
                .mapToInt(s -> s == null ? 0 : s.length()).max().orElse(0);
        return n + " 条，最长 " + maxLen + " 字符";
    }

    /**
     * 「挂不上的列」这一片。
     *
     * <p>三种情形分开说：产出了清单 → 渲染行与原因分布；没产出 → 「未产出」占位；
     * <b>配了端点但探不通</b> → 显式错误码与未判定标记（不留空白、不静默隐藏）。
     *
     * <p>「压根没配端点」不算不可达：术语对照是可选增强，没配时信息科该去配环境变量，
     * 而不是去查网络。把两种情形混成一条错误码，运维会照着错误提示白排查。
     * 未配端点时若清单里确有未判定列，由模板的「未判定」提示负责说明。
     */
    private static UnmappedShard shard(String viewName, Optional<UnmappedList> list,
                                       TerminologyClient.Check check) {
        if (check.isConfigured() && !check.online()) {
            String code = check.errorCode() == null || check.errorCode().isEmpty()
                    ? "TERMS_UNREACHABLE" : check.errorCode();
            return new UnmappedShard(false, "挂不上的列（本批）", viewName, 0, 0, true, 0.0, "",
                    List.of(), List.of(), code,
                    "术语服务不可达（" + check.status() + "），本片未判定：这一批里没挂上的列"
                            + "可能是对端没返回结果，不是「判定为没有口径」。对端恢复后需重跑本批。");
        }
        if (list.isEmpty()) {
            return new UnmappedShard(false, "挂不上的列（本批）", viewName, 0, 0, false, 0.0, "",
                    List.of(), List.of(), "", "");
        }
        UnmappedListViewBlock block = UnmappedListViewBlock.of(list.get());
        return new UnmappedShard(true, block.sectionTitle(), block.viewName(), block.totalColumns(),
                block.unmappedCount(), block.undecided(), block.threshold(), block.headline(),
                block.reasonBreakdown(), block.rows(), "", "");
    }

    private static BatchHeader header(String viewName, String batchNo, String registeredAt,
                                      ExpandService.ExpandResult result, MatchReport report,
                                      UnmappedShard shard) {
        int total = report == null ? shard.totalColumns() : report.totalColumns();
        int matched = report == null ? 0 : report.matched().size();
        double threshold = report == null ? shard.threshold() : report.threshold();
        return new BatchHeader(
                viewName == null ? "" : viewName,
                batchNo,
                result == null ? "" : nullToEmpty(result.request()),
                total, matched, shard.unmappedCount(), threshold, fmt(threshold),
                registeredAt,
                result == null ? "" : String.valueOf(result.evaluatedOn()));
    }

    private static String fmt(double v) {
        return String.format("%.2f", v);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
