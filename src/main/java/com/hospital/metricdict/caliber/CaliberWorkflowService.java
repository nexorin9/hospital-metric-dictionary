package com.hospital.metricdict.caliber;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 口径状态推进的唯一入口。所有 {@code setStatus} 调用都从这里出去，
 * 好处是「合法迁移 + 模型路径拦截 + 审计留痕」三件事没法被绕过：
 * 业务层拿不到裸的 CaliberRepository 之外的状态改写口子。
 *
 * <p>推进顺序固定为：读当前态 → 依赖环闸口 → 状态机校验 → 写审计行 → 改状态。
 * 审计先于状态落库：审计写失败则状态压根没动，不会出现「状态变了但查不到谁改的」。
 *
 * <p>依赖环闸口只在推进「已发布」时才过：提案与待确认阶段发现环，
 * 影响的是确认时的人要不要再看一眼，而不是让写都写不进去。
 * 闸口未配置（{@code cycleGuard == null}）时不做环校验——装配方明确选择不接这条路径。
 */
public class CaliberWorkflowService {

    private final CaliberRepository calibers;
    private final CaliberAuditRepository audits;
    private final com.hospital.metricdict.graph.DependencyCycleGuard cycleGuard;

    public CaliberWorkflowService(CaliberRepository calibers, CaliberAuditRepository audits) {
        this(calibers, audits, null);
    }

    public CaliberWorkflowService(CaliberRepository calibers,
                                  CaliberAuditRepository audits,
                                  com.hospital.metricdict.graph.DependencyCycleGuard cycleGuard) {
        if (calibers == null || audits == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "口径状态推进服务缺少仓储注入，拒绝启动");
        }
        this.calibers = calibers;
        this.audits = audits;
        this.cycleGuard = cycleGuard;
    }

    public void initSchema() {
        calibers.initSchema();
        audits.initSchema();
        if (cycleGuard != null) {
            cycleGuard.initSchema();
        }
    }

    /**
     * 推进某口径某版到目标状态。
     *
     * @param initiator 发起方；模型输出路径只能落到 提案/待确认，否则被拒
     * @param basisKind  依据类型（规则指纹 / 提示摘要指纹 / 人工说明）
     * @param basisRaw   依据原文，内部只落摘要指纹
     * @return 落库的审计行
     */
    public CaliberAuditEntry setStatus(String caliberCode,
                                       int version,
                                       CaliberStatus target,
                                       TransitionInitiator initiator,
                                       String operator,
                                       String basisKind,
                                       String basisRaw) {
        Caliber current = calibers.findVersion(caliberCode, version)
                .orElseThrow(() -> new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                        "口径 '%s' 第 %d 版在院内字典中不存在，拒绝推进状态", caliberCode, version));
        CaliberStatus from = current.status();
        CaliberStateMachine.assertCanTransition(from, target, initiator, caliberCode);

        // 依赖环闸口：环内口径无法确定重算顺序，发布不予放行（豁免后由守卫放行）
        if (cycleGuard != null && target == CaliberStatus.PUBLISHED) {
            cycleGuard.assertPublishable(caliberCode, version);
        }

        Instant at = Instant.now();
        CaliberAuditEntry entry = audits.append(caliberCode, version, actionFor(from, target),
                from, target, operator, at, basisKind, basisRaw);
        try {
            calibers.updateStatus(caliberCode, version, target, at);
        } catch (DictionaryException e) {
            throw new DictionaryException(DictionaryErrorCode.AUDIT_NOT_PERSISTED,
                    "口径 '%s' 第 %d 版状态推进失败，审计行 %d 已记录待核对：%s",
                    caliberCode, version, entry.auditId(), e.getMessage(), e);
        }
        return entry;
    }

    /**
     * 回滚：以某个已废止归档版本为源，生成一个新版本（prev_version 指向被回滚版本）。
     *
     * <p>历史不可改写——被回滚的旧版本连同它的 prev_version 一律原样保留，
     * 新版本落 待确认，仍需人工确认后才算回到现行。回滚失败时不留下半截版本。
     */
    public Caliber rollback(String caliberCode,
                            int archivedVersion,
                            String operator,
                            String basisKind,
                            String basisRaw) {
        Caliber source = calibers.findVersion(caliberCode, archivedVersion)
                .orElseThrow(() -> new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                        "待回滚的口径 '%s' 第 %d 版在院内字典中不存在", caliberCode, archivedVersion));
        if (!source.isArchived()) {
            throw new DictionaryException(DictionaryErrorCode.ROLLBACK_TARGET_NOT_ARCHIVED,
                    "口径 '%s' 第 %d 版当前为「%s」，未处于已废止归档态，拒绝回滚",
                    caliberCode, archivedVersion, source.status().zh());
        }

        int newVersion = calibers.nextVersion(caliberCode);
        Caliber rolled = Caliber.builder()
                .caliberCode(source.caliberCode())
                .version(newVersion)
                .caliberName(source.caliberName())
                .parentCode(source.parentCode())
                .caliberText(source.caliberText())
                .effectiveFrom(LocalDate.now())
                .effectiveTo(null)
                .prevVersion(archivedVersion)
                .status(CaliberStatus.PENDING_CONFIRM)
                .declaredDownstream(source.declaredDownstream())
                .build();

        CaliberAuditEntry entry = audits.append(caliberCode, newVersion, CaliberAuditEntry.ACTION_ROLLBACK,
                CaliberStatus.RETIRED, CaliberStatus.PENDING_CONFIRM, operator, Instant.now(),
                basisKind, basisRaw);
        try {
            calibers.save(rolled);
        } catch (DictionaryException e) {
            throw new DictionaryException(DictionaryErrorCode.DB_UNAVAILABLE,
                    "口径 '%s' 回滚生成第 %d 版失败（审计行 %d 已记录待核对）：%s",
                    caliberCode, newVersion, entry.auditId(), e.getMessage(), e);
        }
        return rolled;
    }

    /** 按口径编码回放全部变更，用于「这条口径到底被谁改过」的核对。 */
    public List<CaliberAuditEntry> replay(String caliberCode) {
        return audits.replay(caliberCode);
    }

    public Caliber findCaliber(String caliberCode, int version) {
        return calibers.findVersion(caliberCode, version)
                .orElseThrow(() -> new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                        "口径 '%s' 第 %d 版在院内字典中不存在", caliberCode, version));
    }

    private static String actionFor(CaliberStatus from, CaliberStatus to) {
        if (!to.isArchived() && from == CaliberStatus.PROPOSED) {
            return CaliberAuditEntry.ACTION_CONFIRM_PENDING;
        }
        return switch (to) {
            case PENDING_CONFIRM -> CaliberAuditEntry.ACTION_CONFIRM_PENDING;
            case PUBLISHED -> CaliberAuditEntry.ACTION_PUBLISH;
            case RETIRED -> CaliberAuditEntry.ACTION_RETIRE;
            case PROPOSED -> CaliberAuditEntry.ACTION_MODEL_DRAFT;
        };
    }
}
