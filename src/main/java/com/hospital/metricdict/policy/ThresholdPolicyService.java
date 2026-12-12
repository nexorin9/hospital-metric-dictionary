package com.hospital.metricdict.policy;

import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.MatchPath;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 阈值策略服务：调阈值必须<b>先落审计、再换生效值</b>，顺序不可颠倒。
 *
 * <p>为什么不能反过来：反过来就会出现「审计没写进去、阈值已经换了」的状态，
 * 事后回放审计看到的最后一次变更是旧值，而当时跑的结果用的是新值——
 * 这条不一致比没有审计更难查。所以审计写失败时，新阈值<b>不予生效</b>，
 * 沿用原阈值继续跑（{@link DictionaryErrorCode#THRESHOLD_CHANGE_NOT_AUDITED}）。
 *
 * <p>未接入审计仓储时根本不允许调阈值，而不是「先改了再说，等接上仓储再补审计」——
 * 补不上的那种审计等于没有审计。
 *
 * <p>支持预约生效：{@code effectiveAt} 在未来时变更先入审计、暂不换生效值，
 * 到点由 {@link #refresh()} 兑现。这样「下周一零点起按新阈值跑」不需要重启进程，
 * 也不需要有人记得那天再来改一次。
 */
public class ThresholdPolicyService {

    private final ThresholdPolicyAuditRepository audit;
    private final Clock clock;

    private PathThresholdPolicy active;
    private int version;
    private final List<ThresholdPolicyEntry> pending = new ArrayList<>();

    /** 审计仓储可为 null，但那样 {@link #changeThreshold} 一律拒绝执行。 */
    public ThresholdPolicyService(ThresholdPolicyAuditRepository audit) {
        this(audit, PathThresholdPolicy.defaults(), Clock.systemUTC());
    }

    public ThresholdPolicyService(ThresholdPolicyAuditRepository audit,
                                  PathThresholdPolicy initial,
                                  Clock clock) {
        this.audit = audit;
        this.active = initial == null ? PathThresholdPolicy.defaults() : initial;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.version = audit == null ? 0 : audit.maxVersion();
        replayFromAudit();
    }

    /**
     * 进程重启后按审计回放阈值状态：已到生效时间的变更直接叠加回生效值，
     * 尚未到点的预约变更重新入 pending 等待 {@link #refresh()} 兑现。
     *
     * <p>不做这一步的后果很具体：预约变更由上一进程写下、重启后没人兑现，
     * 到点时跑的还是旧阈值，而审计里明明记着「应当改」——审计与实际生效值对不上，
     * 比没有审计更难查。
     */
    private void replayFromAudit() {
        if (audit == null) {
            return;
        }
        Instant now = Instant.now(clock);
        for (ThresholdPolicyEntry e : audit.replay()) {
            if (e.scheduled(now)) {
                pending.add(e);
            } else {
                active = active.withThreshold(e.path(), e.newThreshold());
            }
        }
    }

    public PathThresholdPolicy active() {
        return active;
    }

    public int version() {
        return version;
    }

    public String oneLine() {
        return "阈值策略 v" + version + "：" + active.describe();
    }

    /** 尚未到生效时间的预约变更。 */
    public List<ThresholdPolicyEntry> pending() {
        return List.copyOf(pending);
    }

    /**
     * 变更某条路径的置信度阈值。
     *
     * @param effectiveAt 生效时间；null 或已到期即立即生效
     * @return 落库的审计条目（含版本号与生效时间）
     * @throws DictionaryException 越界（{@code THRESHOLD_OUT_OF_RANGE}）、
     *                              未接审计（{@code THRESHOLD_AUDIT_NOT_CONFIGURED}）、
     *                              审计写失败（{@code THRESHOLD_CHANGE_NOT_AUDITED}，此时生效值不变）
     */
    public ThresholdPolicyEntry changeThreshold(MatchPath path,
                                                double newThreshold,
                                                String operator,
                                                Instant effectiveAt,
                                                String note) {
        if (audit == null) {
            throw new DictionaryException(DictionaryErrorCode.THRESHOLD_AUDIT_NOT_CONFIGURED,
                    "阈值审计仓储未接入，拒绝变更路径 '%s' 的阈值", path == null ? "?" : path.zh());
        }
        // 先做取值与范围校验：越界的阈值连审计行都不该留下
        double old = active.thresholdFor(path);
        PathThresholdPolicy candidate = active.withThreshold(path, newThreshold);

        Instant now = Instant.now(clock);
        int nextVersion = version + 1;
        ThresholdPolicyEntry entry = audit.append(nextVersion, path, old, newThreshold,
                operator, now, effectiveAt == null ? now : effectiveAt,
                basisKindFor(path), path.name() + " " + old + "→" + newThreshold, note);

        // 审计已落库，此刻才允许换生效值
        version = nextVersion;
        if (entry.scheduled(now)) {
            pending.add(entry);
        } else {
            active = candidate;
        }
        return entry;
    }

    /** 立即生效的便捷重载。 */
    public ThresholdPolicyEntry changeThreshold(MatchPath path, double newThreshold,
                                                String operator, String note) {
        return changeThreshold(path, newThreshold, operator, Instant.now(clock), note);
    }

    /** 兑现所有已到生效时间的预约变更，按版本顺序依次叠加。 */
    public List<ThresholdPolicyEntry> refresh() {
        Instant now = Instant.now(clock);
        List<ThresholdPolicyEntry> applied = new ArrayList<>();
        List<ThresholdPolicyEntry> stillPending = new ArrayList<>();
        List<ThresholdPolicyEntry> ordered = new ArrayList<>(pending);
        ordered.sort(Comparator.comparingInt(ThresholdPolicyEntry::policyVersion));
        for (ThresholdPolicyEntry e : ordered) {
            if (e.scheduled(now)) {
                stillPending.add(e);
            } else {
                active = active.withThreshold(e.path(), e.newThreshold());
                applied.add(e);
            }
        }
        pending.clear();
        pending.addAll(stillPending);
        return applied;
    }

    /** 全部阈值变更历史（自审计表回放）；未接审计时返回空列表而非报错。 */
    public List<ThresholdPolicyEntry> history() {
        return audit == null ? List.of() : audit.replay();
    }

    private static String basisKindFor(MatchPath path) {
        return path == MatchPath.MODEL ? BasisDigest.KIND_PROMPT_DIGEST : BasisDigest.KIND_RULE_FINGERPRINT;
    }
}
