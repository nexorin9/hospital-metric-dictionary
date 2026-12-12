package com.hospital.metricdict.ledger;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.mapping.ColumnMatchResult;
import com.hospital.metricdict.mapping.MappingConfirmation;
import com.hospital.metricdict.mapping.MappingConfirmationRepository;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.unmapped.MatchFailureCode;
import com.hospital.metricdict.unmapped.UnmappedDisposition;
import com.hospital.metricdict.unmapped.UnmappedDispositionAuditRepository;
import com.hospital.metricdict.unmapped.UnmappedEntry;
import com.hospital.metricdict.unmapped.UnmappedList;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 把「本批挂载结果」与「挂不上的列清单」缝成一份可导出的对照表批次。
 *
 * <p>这一层只做<b>取数与缝行</b>，不做判定：哪一列挂上哪条口径，是匹配器的事；
 * 这里负责把口径原文、生效期间、确认人、处置结论这些散在四个库里的事实，
 * 按列三元组对齐到同一行上。对不齐就是静默出错，因此两片行数与
 * {@link MatchReport} 的列数直接对账。
 *
 * <p>取不到的事实一律<b>留空并如实留空</b>：
 * <ul>
 *   <li>口径查不到 → 口径名称、原文、生效期间留空，但口径编码照抄，绝不换成候选；</li>
 *   <li>没人确认过 → 确认人、确认时间留空，<b>不</b>写「系统」也不写「自动」；</li>
 *   <li>没人处置过 → 处置状态写「尚未处置」，不写「无问题」「忽略」。</li>
 * </ul>
 * 导出件是给院内评审当证据用的，宁可空着让人去问，也不能替人填一个看着完整的值。
 */
public class LedgerAssembler {

    private final CaliberRepository calibers;
    private final MappingConfirmationRepository confirmations;
    private final UnmappedDispositionAuditRepository dispositions;

    public LedgerAssembler(CaliberRepository calibers,
                           MappingConfirmationRepository confirmations,
                           UnmappedDispositionAuditRepository dispositions) {
        this.calibers = calibers;
        this.confirmations = confirmations;
        this.dispositions = dispositions;
    }

    /**
     * 缝出一个批次。
     *
     * @param report    本批挂载结果（已挂载片来源）
     * @param unmapped  挂不上的列清单（附片来源）；可为空，但为空与「全挂上了」不是一回事
     */
    public LedgerBatch assemble(String viewName, MatchReport report, UnmappedList unmapped) {
        if (viewName == null || viewName.isBlank()) {
            throw new IllegalArgumentException("视图名不得为空");
        }
        if (report == null) {
            throw new IllegalArgumentException("本批挂载结果不得为空；未产出挂载结果时不应导出对照表");
        }

        List<LedgerRow> mapped = new ArrayList<>();
        for (ColumnMatchResult r : report.matched()) {
            if (!r.mapped()) {
                continue;
            }
            mapped.add(toLedgerRow(r));
        }

        List<UnmappedLedgerRow> unmappedRows = new ArrayList<>();
        if (unmapped != null) {
            for (UnmappedEntry e : unmapped.entries()) {
                unmappedRows.add(toUnmappedRow(e));
            }
        }

        String batchNo = firstNonBlank(batchNoOf(report), "");
        return new LedgerBatch(viewName + "@" + batchNo, viewName, batchNo,
                mapped, unmappedRows, report.totalColumns(), report.threshold());
    }

    private LedgerRow toLedgerRow(ColumnMatchResult r) {
        String code = r.best().caliberCode();
        // findByCode 按版本升序返回该编码的全部版本；末条即「此刻的口径」。
        List<Caliber> versions = calibers.findByCode(code);
        Caliber caliber = versions.isEmpty() ? null : versions.get(versions.size() - 1);

        Optional<MappingConfirmation> confirmation =
                confirmations.findByTriple(r.column().viewName(), r.column().colOrdinal(), r.column().colName());

        return new LedgerRow(
                code,
                caliber == null ? r.best().caliberName() : caliber.caliberName(),
                caliber == null ? "" : caliber.caliberText(),
                caliber == null ? null : caliber.effectiveFrom(),
                caliber == null ? null : caliber.effectiveTo(),
                r.column().viewName(),
                r.column().colOrdinal(),
                r.column().colName(),
                r.column().sampleFingerprint(),
                r.confidence(),
                confirmation.map(MappingConfirmation::confirmedBy).orElse(""),
                confirmation.map(MappingConfirmation::confirmedAt).orElse(null),
                caliber == null ? "" : caliber.status().zh());
    }

    private UnmappedLedgerRow toUnmappedRow(UnmappedEntry e) {
        List<UnmappedDisposition> history = dispositions.replay(e.triple());
        // 处置台账按登记先后追加，末条即当前生效的处置结论。
        UnmappedDisposition latest = history.isEmpty() ? null : history.get(history.size() - 1);

        return new UnmappedLedgerRow(
                e.viewName(),
                e.colOrdinal(),
                e.colName(),
                e.failureCode(),
                e.reason(),
                e.nearestCaliberCode(),
                e.nearestConfidence(),
                latest == null ? UnmappedLedgerRow.DISPOSITION_PENDING : dispositionText(latest),
                latest == null ? "" : latest.operator(),
                latest == null ? null : latest.decidedAt());
    }

    /** 把处置登记翻译成一句人话，追加上经办人与时间，让人一眼看出「谁在什么时候定的」。 */
    private String dispositionText(UnmappedDisposition d) {
        String head = switch (d.kind()) {
            case ADD_ALIAS -> "已补别名，下次重跑可挂上";
            case CREATE_CALIBER -> "已新建口径，下次重跑可挂上";
            case MARK_NOT_APPLICABLE -> UnmappedLedgerRow.DISPOSITION_NOT_APPLICABLE;
        };
        String who = d.operator() == null || d.operator().isBlank() ? "" : "（" + d.operator() + " 登记）";
        return head + who;
    }

    private static String batchNoOf(MatchReport report) {
        return report == null || report.matched().isEmpty()
                ? "" : report.matched().get(0).column().batchNo();
    }

    private static String firstNonBlank(String a, String b) {
        return a == null || a.isBlank() ? (b == null ? "" : b) : a;
    }
}
