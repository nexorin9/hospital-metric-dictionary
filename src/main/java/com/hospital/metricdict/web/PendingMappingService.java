package com.hospital.metricdict.web;

import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditEntry;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.caliber.TransitionInitiator;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.integration.MasterDataPublishService;
import com.hospital.metricdict.integration.PublishCommand;
import com.hospital.metricdict.integration.WriteBackReplayQueue;
import com.hospital.metricdict.mapping.ColumnMatchResult;
import com.hospital.metricdict.mapping.IdempotencyKey;
import com.hospital.metricdict.mapping.MappingConfirmation;
import com.hospital.metricdict.mapping.MappingConfirmationRepository;
import com.hospital.metricdict.mapping.MappingConfirmService;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.policy.PathThresholdPolicy;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 「待确认映射列表 + 逐条确认/退回」这一个界面的全部业务逻辑。
 *
 * <p>本类是本产品<b>唯一的状态推进者</b>所在：口径从「待确认」走到「已发布」只有一条路——
 * 人在这一页点「确认」，先落确认记录，再调主数据写回三端点，<b>三段写回全成才置已发布</b>。
 * 界面上不存在第二条通往「已发布」的入口，所以「未确认过的映射不会出现在已发布视图」这条约束
 * 是结构上成立的，而不是靠约定维持的：
 * <ol>
 *   <li>已发布视图的行来自「在册确认记录」与「口径状态为 PUBLISHED」的交集；没被确认过的列压根不在集合里。</li>
 *   <li>待确认视图把这一列从已发布片中排除——同一列同一时刻只会出现在其中一片。</li>
 * </ol>
 *
 * <p><b>写回失败为什么不改状态</b>：院内主数据没接上、或某一段返回 5xx 时，把口径先置已发布
 * 等于让全院统计按一条从没写回过的口径出数，比什么都不做更糟。失败时本类保持待确认，
 * 把错误码原样摊在页面上，并给出重试入口（写回失败的条目会被推进重放队列，由运维重试）。
 *
 * <p><b>幂等命中仍然要继续写回</b>：这是最容易写错的一处。如果按「命中幂等键就直接返回成功」
 * 提前收工，那么一条「确认成功但当时写回失败」的映射，运维重试时会永远命中幂等键而再也走不到写回，
 * 死锁在待确认。所以只有<b>冲突</b>才提前返回，幂等命中继续往下跑写回。
 */
public final class PendingMappingService {

    /** 默认视图名与主屏保持一致，避免科务会对着两个入口报不同的视图名。 */
    public static final String DEFAULT_VIEW = MainScreenController.DEFAULT_VIEW;

    /** 映射元素的来源系统：集成面 A 扫到的院内报表库表头。写回体里带给主数据侧做溯源。 */
    public static final String SOURCE_SYSTEM = "院内报表库（只读表头扫描）";

    /** 字段语义类型的可选项。金额与人次口径不同，下游不分类会按同一口径汇总，故必填且要给候选项。 */
    public static final List<String> SEMANTIC_TYPES =
            List.of("计数", "金额", "比率", "构成比", "明细标识");

    /** 退回原因入审计时的摘要上限：审计表存的是摘要指纹，不是长文本。 */
    private static final int DIGEST_MAX = 1000;

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private final MatchReportProvider reportProvider;
    private final MappingConfirmationRepository confirmations;
    private final CaliberRepository calibers;
    private final CaliberAuditRepository audits;
    private final MappingConfirmService confirmService;
    private final MasterDataPublishService publishService;
    private final PathThresholdPolicy policy;
    private final Clock clock;

    public PendingMappingService(MatchReportProvider reportProvider,
                                 MappingConfirmationRepository confirmations,
                                 CaliberRepository calibers,
                                 CaliberAuditRepository audits,
                                 MappingConfirmService confirmService,
                                 MasterDataPublishService publishService,
                                 PathThresholdPolicy policy,
                                 Clock clock) {
        this.reportProvider = reportProvider == null ? MatchReportProvider.EMPTY : reportProvider;
        this.confirmations = confirmations;
        this.calibers = calibers;
        this.audits = audits;
        this.confirmService = confirmService;
        this.publishService = publishService;
        this.policy = policy == null ? PathThresholdPolicy.defaults() : policy;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    // ---------------------------------------------------------------- 列表

    /**
     * 摊开待确认片与已发布片。
     *
     * <p>取数拿不到时返回 {@code produced=false}，页面显示「未产出」而不是空表——
     * 空表会被读成「这一批全部确认完了」，那是结论，不是缺数据。
     */
    public Page page(String viewName) {
        String view = blankToDefault(viewName, DEFAULT_VIEW);
        List<PublishedRow> published = publishedRows(view);
        Optional<MatchReport> report = safeFind(() -> reportProvider.findByView(view));
        if (report.isEmpty()) {
            return new Page(view, false,
                    "本批未产出挂载结果（尚未跑匹配，不代表所有列都挂上了）。",
                    List.of(), published);
        }
        Map<String, PublishedRow> publishedByTriple = new LinkedHashMap<>();
        for (PublishedRow row : published) {
            publishedByTriple.put(row.triple(), row);
        }

        List<PendingRow> pending = new ArrayList<>();
        for (ColumnMatchResult matched : report.get().matched()) {
            if (matched.column() == null) {
                continue;
            }
            String triple = matched.triple();
            if (publishedByTriple.containsKey(triple)) {
                // 同一列同一时刻只在已发布片出现一次
                continue;
            }
            pending.add(pendingRow(view, matched));
        }
        return new Page(view, true,
                report.get().matched().isEmpty() ? "本批没有挂上任何列，无需逐条确认。" : "",
                pending, published);
    }

    private PendingRow pendingRow(String view, ColumnMatchResult matched) {
        var column = matched.column();
        MatchCandidate best = matched.best();
        String caliberCode = best == null ? "" : best.caliberCode();
        Caliber caliber = findCaliber(caliberCode);
        int version = caliber == null ? 1 : caliber.version();
        MappingConfirmation onRecord = current(view, column.colOrdinal(), column.colName()).orElse(null);

        Rejection rejection = onRecord == null ? lastRejection(caliberCode) : null;
        String stateText;
        boolean retryable = false;
        String retryEntry = "";
        if (onRecord != null) {
            WriteBackReplayQueue.PendingWriteBack pendingWrite =
                    publishService == null ? null : publishService.replayQueue()
                            .pending(onRecord.caliberCode(), onRecord.caliberVersion()).orElse(null);
            retryable = pendingWrite != null;
            retryEntry = retryable ? retryText(pendingWrite) : "";
            stateText = retryable ? "已确认 · 写回未完成，待重试" : "已确认 · 写回未完成";
        } else {
            stateText = rejection == null ? "待确认" : "已退回";
        }

        MatchPath path = best == null ? MatchPath.EXACT : best.path();
        double threshold = policy.thresholdFor(path);
        double confidence = best == null ? 0.0 : best.confidence();

        return new PendingRow(
                column.triple(), column.colOrdinal(), column.colName(), column.sampleFingerprint(),
                column.batchNo(),
                caliberCode, version,
                best == null ? "" : best.caliberName(),
                caliber == null ? "" : caliber.caliberText(),
                effectivePeriod(caliber),
                caliber == null ? "" : caliber.status().zh(),
                path.zh(), confidence, threshold, confidence < threshold,
                basisSummary(best),
                onRecord == null ? null : onRecord.rowVersion(),
                stateText, retryable, retryEntry,
                rejection == null ? "" : rejection.reason());
    }

    /** 依据摘要：给人看的一句话，说明这一列为什么挂到这条口径上（模型路径要能看到依据来自模型）。 */
    private static String basisSummary(MatchCandidate best) {
        if (best == null) {
            return "（无候选依据）";
        }
        String head = switch (best.path()) {
            case MODEL -> "模型建议";
            case CONCEPT_MAP -> "已发布映射";
            default -> best.path().zh() + "路径";
        };
        return head + "：" + (best.reason() == null ? "（无说明）" : best.reason());
    }

    /**
     * 已发布片：<b>在册确认记录</b>与<b>口径状态为已发布</b>的交集。
     *
     * <p>这就是「未确认过的映射不出现在已发布视图」的落点——没进过确认记录的行，
     * 无论口径本身多新多准，都进不了这个集合。
     */
    private List<PublishedRow> publishedRows(String view) {
        List<PublishedRow> rows = new ArrayList<>();
        if (confirmations == null) {
            return rows;
        }
        for (MappingConfirmation c : confirmations.findAll()) {
            if (!view.equals(c.viewName())) {
                continue;
            }
            Caliber caliber = calibers.findVersion(c.caliberCode(), c.caliberVersion()).orElse(null);
            if (caliber == null || caliber.status() != CaliberStatus.PUBLISHED) {
                continue;
            }
            rows.add(new PublishedRow(
                    c.viewName() + "#" + c.colOrdinal() + "#" + c.colName(),
                    c.colOrdinal(),
                    c.colName(), c.caliberCode(), c.caliberVersion(), caliber.caliberName(),
                    c.confirmedBy(), TS.format(c.confirmedAt()), c.rowVersion(),
                    caliber.status().zh()));
        }
        return rows;
    }

    // ---------------------------------------------------------------- 确认

    /** 受理一次人工确认：落确认记录 → 三段写回 → 全成才置已发布。 */
    public ActionResult confirm(ConfirmForm form) {
        String missing = firstBlank(
                text(form.confirmedBy(), "请填写确认人（工号或姓名）：口径生效必须能追溯到具体的人，模型输出不得代填。"),
                text(form.fieldName(), "请填写字段名：写回给主数据的字段没有名字，下游接不上。"),
                text(form.semanticType(), "请选择语义类型：金额与人次口径不同，不分类的下游会按同一口径汇总。"),
                text(form.description(), "请填写口径说明：没有说明的语义在评审时无法逐字核对。"));
        if (missing != null) {
            return ActionResult.invalid(DictionaryErrorCode.MISSING_FIELD.name(), missing);
        }

        MappingConfirmService.ConfirmOutcome outcome = confirmService.confirm(
                new MappingConfirmService.ConfirmRequest(
                        form.viewName(), form.colOrdinal(), form.colName(),
                        form.sampleFingerprint(), form.caliberCode(), form.caliberVersion(),
                        form.confirmedBy().trim(), parseRowVersion(form.rowVersion())));
        if (outcome.conflicted()) {
            // 冲突不写回：先到者的结论保持原样，这里没有「非补不可」的理由。
            return new ActionResult(false, false, false, true, "确认冲突",
                    outcome.errorCode(), outcome.message(), false, "",
                    outcome.current().caliberCode(), outcome.current().caliberVersion(),
                    outcome.current().rowVersion());
        }

        Caliber caliber = calibers.findVersion(form.caliberCode(), form.caliberVersion()).orElse(null);
        String note = "人工确认：" + form.colName() + " → " + form.caliberCode() + " v" + form.caliberVersion();
        PublishCommand command = new PublishCommand(
                form.caliberCode(), form.caliberVersion(),
                List.of(new PublishCommand.MappingElement(form.viewName(), form.colOrdinal(),
                        form.colName(), SOURCE_SYSTEM, form.sampleFingerprint())),
                List.of(new PublishCommand.FieldSemantics(form.fieldName().trim(),
                        form.semanticType().trim(), form.description().trim())),
                form.confirmedBy().trim(), Instant.now(clock),
                IdempotencyKey.of(form.viewName(), form.colName(), form.sampleFingerprint(),
                        form.caliberCode(), form.caliberVersion()).value());

        try {
            MasterDataPublishService.PublishOutcome published =
                    publishService.publish(command, TransitionInitiator.HUMAN_CONFIRM,
                            form.confirmedBy().trim(), BasisDigest.KIND_MANUAL_NOTE, note);
            return new ActionResult(true, published.published(), outcome.hit(),
                    false, published.statusText(), null, published.statusText(), false, "",
                    form.caliberCode(), form.caliberVersion(),
                    outcome.current() == null ? null : outcome.current().rowVersion());
        } catch (DictionaryException e) {
            // 写回失败：状态保持待确认，错误码原样透出，并给出重试入口。
            String retryEntry = retryEntryFor(form.caliberCode(), form.caliberVersion());
            String message = e.getMessage()
                    + (caliber == null ? "" : "（口径 " + caliber.caliberCode() + " v"
                    + caliber.version() + " 仍为「" + caliber.status().zh() + "」）");
            return new ActionResult(false, false, outcome.hit(), false, "写回未完成",
                    e.code(), message, !retryEntry.isBlank(), retryEntry,
                    form.caliberCode(), form.caliberVersion(), null);
        }
    }

    /**
     * 退回一条待确认映射。
     *
     * <p><b>退回必须填原因，且原因入审计</b>：不填原因就退回等于把一条挂载结论悄悄抹掉，
     * 事后没人说得清当初为什么否掉它。
     *
     * <p><b>退回不改口径状态</b>：待确认 → 提案在状态机里是非法转换；且退回的是
     * 「这一列挂这条口径不对」，不是「这条口径本身错了」。故 from/to 记同一状态，
     * 退回痕迹只落审计行，待确认片上仍能看到这条列（它确实还没确认）。
     */
    public ActionResult reject(RejectForm form) {
        if (form.reason() == null || form.reason().isBlank()) {
            return ActionResult.invalid(DictionaryErrorCode.MISSING_FIELD.name(),
                    "退回必须填写原因：不填原因就退回，等于把一条挂载结论悄悄抹掉，"
                            + "事后没人说得清当初为什么否掉它。");
        }
        CaliberStatus current = calibers.findVersion(form.caliberCode(), form.caliberVersion())
                .map(Caliber::status).orElse(CaliberStatus.PENDING_CONFIRM);
        String digest = truncate("退回原因（" + form.colName() + " → " + form.caliberCode()
                + " v" + form.caliberVersion() + "）：" + form.reason().trim());
        audits.append(form.caliberCode(), form.caliberVersion(),
                CaliberAuditEntry.ACTION_MAPPING_REJECTED, current, current,
                form.operator(), Instant.now(clock), BasisDigest.KIND_MANUAL_NOTE, digest);
        return new ActionResult(true, false, false, false, "已退回", null,
                "已退回「" + form.colName() + "」，原因已入审计（口径状态仍为「"
                        + current.zh() + "」，退回不改口径本身的状态）。",
                false, "", form.caliberCode(), form.caliberVersion(), null);
    }

    // ---------------------------------------------------------------- 取值辅助

    private Optional<MappingConfirmation> current(String view, int ordinal, String colName) {
        return confirmations == null
                ? Optional.empty()
                : confirmations.findByTriple(view, ordinal, colName);
    }

    /** 目标口径取现行版本；口径本身没进库时退回 1 版，让写回端按 CALIBER_NOT_FOUND 显式报错。 */
    private Caliber findCaliber(String caliberCode) {
        if (caliberCode == null || caliberCode.isBlank()) {
            return null;
        }
        return calibers.latestOf(caliberCode).orElse(null);
    }

    private Rejection lastRejection(String caliberCode) {
        if (audits == null || caliberCode == null || caliberCode.isBlank()) {
            return null;
        }
        Rejection latest = null;
        for (CaliberAuditEntry entry : audits.replay(caliberCode)) {
            if (CaliberAuditEntry.ACTION_MAPPING_REJECTED.equals(entry.action())
                    && (latest == null || entry.auditId() > latest.auditId())) {
                latest = new Rejection(entry.auditId(), entry.operatedAt(), entry.basisDigest());
            }
        }
        return latest;
    }

    private String retryEntryFor(String caliberCode, int version) {
        if (publishService == null) {
            return "";
        }
        return publishService.replayQueue().pending(caliberCode, version)
                .map(PendingMappingService::retryText).orElse("");
    }

    private static String retryText(WriteBackReplayQueue.PendingWriteBack pending) {
        return "重试入口：重放队列 #" + pending.replayId() + "（" + pending.stateText() + "）";
    }

    private static String effectivePeriod(Caliber caliber) {
        if (caliber == null) {
            return "";
        }
        LocalDate from = caliber.effectiveFrom();
        LocalDate to = caliber.effectiveTo();
        String left = from == null ? "未标" : from.toString();
        return left + " 至 " + (to == null ? "长期有效" : to.toString());
    }

    private static String text(String value, String error) {
        return value == null || value.isBlank() ? error : null;
    }

    private static String firstBlank(String... values) {
        for (String v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static String truncate(String s) {
        return s.length() <= DIGEST_MAX ? s : s.substring(0, DIGEST_MAX);
    }

    private static Integer parseRowVersion(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            // 页面上不该出现非数字行版本；当成「没看见当前态」，走冲突分支而不是静默覆盖。
            return null;
        }
    }

    private static String blankToDefault(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private <T> Optional<T> safeFind(java.util.function.Supplier<Optional<T>> finder) {
        try {
            return finder.get();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    // ---------------------------------------------------------------- 载体

    /** 待确认片的一行：列、口径、置信度、依据摘要与当前状态。 */
    public record PendingRow(String triple, int colOrdinal, String colName, String sampleFingerprint,
                             String batchNo, String caliberCode, int caliberVersion, String caliberName,
                             String caliberText, String effectivePeriod, String caliberStatus,
                             String pathZh, double confidence, double threshold, boolean needsReview,
                             String basisSummary, Long rowVersion, String stateText,
                             boolean retryable, String retryEntry, String rejectedReason) {
    }

    /** 已发布片的一行：确认人与确认时间都在，行才进得来。 */
    public record PublishedRow(String triple, int colOrdinal, String colName, String caliberCode, int caliberVersion,
                               String caliberName, String confirmedBy, String confirmedAt,
                               long rowVersion, String caliberStatus) {
    }

    /** 一页两片。{@code produced=false} 表示本批匹配结果未产出，两片都不得当成结论。 */
    public record Page(String viewName, boolean produced, String emptyNote,
                       List<PendingRow> pending, List<PublishedRow> published) {
        public int pendingCount() {
            return pending.size();
        }

        public int publishedCount() {
            return published.size();
        }
    }

    /** 确认表单。{@code rowVersion} 是页面上看见的在册行版本，原样带回来做乐观锁。 */
    public record ConfirmForm(String viewName, int colOrdinal, String colName, String sampleFingerprint,
                              String caliberCode, int caliberVersion, String confirmedBy, String rowVersion,
                              String fieldName, String semanticType, String description) {
    }

    /** 退回表单。 */
    public record RejectForm(String viewName, int colOrdinal, String colName, String caliberCode,
                             int caliberVersion, String operator, String reason) {
    }

    /** 一次确认/退回动作的结局，直接摊到页面上。 */
    public record ActionResult(boolean ok, boolean published, boolean idempotent, boolean conflicted,
                               String stateText, String errorCode, String message,
                               boolean retryable, String retryEntry,
                               String caliberCode, int caliberVersion, Long currentRowVersion) {

        static ActionResult invalid(String errorCode, String message) {
            return new ActionResult(false, false, false, false, "未受理", errorCode, message,
                    false, "", "", 0, null);
        }
    }

    private record Rejection(long auditId, Instant at, String reason) {
    }
}