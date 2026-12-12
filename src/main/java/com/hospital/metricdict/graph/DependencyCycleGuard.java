package com.hospital.metricdict.graph;

import java.time.Instant;
import java.util.List;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditEntry;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

/**
 * 依赖环守卫：口径依赖图上跑强连通分量，检出环就挡住发布。
 *
 * <p><b>为什么环要挡发布</b>：口径之间靠依赖决定重算顺序，A 等 B、B 又等 A，
 * 这条环无论从哪头起算都排不出先后。发布出去之后，报表上出现的数字
 * 就说不清是按哪套口径算出来的——这不是精度问题，是「没法解释」。
 * 所以宁可先不发。
 *
 * <p><b>环不等于错</b>：历史口径里确有双向引用且已在用的（当初没人敢删），
 * 这类不靠藏环解决，靠 {@link #grantExemption} 留一条有主、有理由、可查的放行。
 * 放行本身进审计（{@link CaliberAuditEntry#ACTION_CYCLE_EXEMPT}），
 * 与状态变更审计同表同一条时间线。
 *
 * <p>每次调用都按当前字典重建图：口径随时在改，缓存下来的环结论第二天就成了错的。
 */
public class DependencyCycleGuard {

    private final CaliberRepository calibers;
    private final CaliberAuditRepository audits;
    private final CycleExemptionRepository exemptions;
    private final DerivedDependencySource derivedSource;

    public DependencyCycleGuard(CaliberRepository calibers,
                                CaliberAuditRepository audits,
                                CycleExemptionRepository exemptions,
                                DerivedDependencySource derivedSource) {
        this.calibers = calibers;
        this.audits = audits;
        this.exemptions = exemptions;
        this.derivedSource = derivedSource == null ? DerivedDependencySource.none() : derivedSource;
    }

    /** 无豁免仓储的只读用法（只检环、不放行）。 */
    public static DependencyCycleGuard readOnly(CaliberRepository calibers, DerivedDependencySource derivedSource) {
        return new DependencyCycleGuard(calibers, null, null, derivedSource);
    }

    public void initSchema() {
        if (exemptions != null) {
            exemptions.initSchema();
        }
    }

    /** 重建依赖图。节点取未归档口径（{@code expansionCandidates} 已排除 已废止）。 */
    public DependencyGraph buildGraph() {
        List<Caliber> candidates = calibers.expansionCandidates();
        return new DependencyGraphBuilder(candidates, derivedSource).build();
    }

    /** 检环结果：全部环 + 精确强连通分量总数。 */
    public DependencyGraph.Cycles inspect() {
        return buildGraph().detectCycles();
    }

    /**
     * 发布前闸口。口径在环里且未持有生效豁免时抛
     * {@link DictionaryErrorCode#CYCLE_BLOCKS_PUBLISH}，消息里带环内全部口径编码。
     *
     * @param caliberCode 待发布口径
     * @param version     待发布版本号
     */
    public void assertPublishable(String caliberCode, int version) {
        DependencyGraph.Cycles cycles = inspect();
        List<String> cycle = cycles.cycleOf(caliberCode);
        if (cycle == null) {
            return;
        }
        if (exemptions != null && exemptions.isExempt(caliberCode)) {
            return;
        }
        throw new DictionaryException(DictionaryErrorCode.CYCLE_BLOCKS_PUBLISH,
                "口径 '%s' 第 %d 版所处依赖环 [%s] 无法确定重算顺序，已阻断发布；"
                        + "请先人工消解该环，或由%s登记放行理由后重试",
                caliberCode, version, String.join(", ", cycle), "口径管理员");
    }

    /**
     * 人工豁免：登记操作人与理由后放行，并写入审计。
     *
     * <p>审计先写、豁免后存——审计写不进去就不给放行，避免出现
     * 「已经放行了但查不到谁放的」。
     *
     * @throws DictionaryException 操作人或理由为空时（{@link DictionaryErrorCode#CYCLE_EXEMPTION_REASON_MISSING}）
     */
    public CycleExemption grantExemption(String caliberCode, int version, String operator, String reason) {
        if (operator == null || operator.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.CYCLE_EXEMPTION_REASON_MISSING,
                    "口径 '%s' 的依赖环放行必须登记操作人，未登记不予放行", caliberCode);
        }
        if (reason == null || reason.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.CYCLE_EXEMPTION_REASON_MISSING,
                    "口径 '%s' 第 %d 版的依赖环放行必须写明理由，无理由不予放行", caliberCode, version);
        }
        if (exemptions == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未配置依赖环豁免仓储，无法登记放行");
        }
        if (audits == null) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "未配置变更审计仓储，依赖环放行不予登记");
        }

        DependencyGraph.Cycles cycles = inspect();
        List<String> cycle = cycles.cycleOf(caliberCode);
        if (cycle == null) {
            throw new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                    "口径 '%s' 当前不在任何依赖环中，无需放行", caliberCode);
        }

        CaliberStatus current = calibers.findVersion(caliberCode, version)
                .map(Caliber::status)
                .orElseThrow(() -> new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                        "口径 '%s' 第 %d 版在院内字典中不存在", caliberCode, version));

        Instant at = Instant.now();
        audits.append(caliberCode, version, CaliberAuditEntry.ACTION_CYCLE_EXEMPT,
                current, current, operator, at, BasisDigest.KIND_MANUAL_NOTE, reason);
        return exemptions.grant(caliberCode, cycle, operator.trim(), reason.trim(), at);
    }
}