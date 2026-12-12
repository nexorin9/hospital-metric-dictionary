package com.hospital.metricdict.caliber;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 口径业务状态机：提案 → 待确认 → 已发布 → 已废止。
 *
 * <p>合法迁移表刻意只有三条：跳级发布（提案 → 已发布）、未确认即废止（待确认 → 已废止）、
 * 已发布回退到草稿（已发布 → 提案）一律拒绝，因为它们会绕过人工确认，
 * 让模型输出直接改写院内主数据的对外表述。归档版本（已废止）不可原地复活——
 * 回滚的落点是「以被回滚版本为 prev_version 生成一个新版本」，见 {@link CaliberWorkflowService#rollback}。
 *
 * <p>非法迁移抛 {@link DictionaryErrorCode#ILLEGAL_TRANSITION}，消息中同时给出当前态与目标态，
 * 便于界面直接展示给填报人；非人工确认路径推进到终态抛
 * {@link DictionaryErrorCode#NON_HUMAN_TRANSITION_REJECTED}。
 */
public final class CaliberStateMachine {

    /** 合法迁移表：from → 允许到达的 to 集合。 */
    private static final Map<CaliberStatus, Set<CaliberStatus>> LEGAL = legalTable();

    private static Map<CaliberStatus, Set<CaliberStatus>> legalTable() {
        Map<CaliberStatus, Set<CaliberStatus>> t = new EnumMap<>(CaliberStatus.class);
        t.put(CaliberStatus.PROPOSED, EnumSet.of(CaliberStatus.PENDING_CONFIRM));
        t.put(CaliberStatus.PENDING_CONFIRM, EnumSet.of(CaliberStatus.PUBLISHED));
        t.put(CaliberStatus.PUBLISHED, EnumSet.of(CaliberStatus.RETIRED));
        t.put(CaliberStatus.RETIRED, EnumSet.noneOf(CaliberStatus.class));
        return Map.copyOf(t);
    }

    /** 模型输出可自行落的状态；越过此集合即视为绕过人工确认。 */
    private static final Set<CaliberStatus> MODEL_ALLOWED_TARGETS =
            EnumSet.of(CaliberStatus.PROPOSED, CaliberStatus.PENDING_CONFIRM);

    private CaliberStateMachine() {
    }

    public static boolean isLegal(CaliberStatus from, CaliberStatus to) {
        return LEGAL.getOrDefault(from, Set.of()).contains(to);
    }

    /** 当前态允许到达的全部目标态；已废止返回空集（回滚走新版本而非原地复活）。 */
    public static Set<CaliberStatus> legalTargets(CaliberStatus from) {
        return LEGAL.getOrDefault(from, Set.of());
    }

    /**
     * 校验一次状态迁移；不合法直接抛可读异常。
     *
     * @param from       当前态（从库中读出，不接受调用方自称的当前态）
     * @param to         目标态
     * @param initiator  发起方，决定模型路径能否推进到终态
     * @param caliberCode 口径编码，仅用于错误消息
     */
    public static void assertCanTransition(CaliberStatus from,
                                           CaliberStatus to,
                                           TransitionInitiator initiator,
                                           String caliberCode) {
        if (from == null || to == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "口径 '%s' 的当前态或目标态缺失，拒绝推进", caliberCode);
        }
        if (initiator == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "口径 '%s' 的状态迁移发起方缺失，拒绝推进", caliberCode);
        }
        if (!initiator.isHuman() && !MODEL_ALLOWED_TARGETS.contains(to)) {
            throw new DictionaryException(DictionaryErrorCode.NON_HUMAN_TRANSITION_REJECTED,
                    "口径 '%s'：%s 不得把状态从「%s」推进到「%s」；模型输出一律落 提案/待确认，"
                            + "推进到该状态必须由人工确认触发",
                    caliberCode, initiator.zh(), from.zh(), to.zh());
        }
        if (!isLegal(from, to)) {
            throw new DictionaryException(DictionaryErrorCode.ILLEGAL_TRANSITION,
                    "口径 '%s' 状态迁移非法：当前态「%s」不能直接迁移到目标态「%s」，"
                            + "合法目标态为 %s；请按 提案→待确认→已发布→已废止 逐级确认",
                    caliberCode, from.zh(), to.zh(), describe(legalTargets(from)));
        }
    }

    private static String describe(Set<CaliberStatus> targets) {
        if (targets.isEmpty()) {
            return "（无；归档版本不可原地复活，请走回滚生成新版本）";
        }
        List<String> zh = new ArrayList<>();
        targets.forEach(s -> zh.add("「" + s.zh() + "」"));
        return String.join("、", zh);
    }
}
