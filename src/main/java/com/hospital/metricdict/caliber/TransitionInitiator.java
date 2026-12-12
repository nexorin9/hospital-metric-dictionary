package com.hospital.metricdict.caliber;

/**
 * 状态迁移的发起方。本产品唯一被允许把口径推到「已发布 / 已废止」的是人工确认动作；
 * 模型输出（ModelGateway 解析结果、规则派生草稿）只能停在「提案 / 待确认」。
 *
 * 该枚举是硬约束的落点：状态机在 {@link CaliberStateMachine#assertCanTransition} 中
 * 按发起方而非调用栈判断来源，模型路径调用 setStatus 一律被拒。
 */
public enum TransitionInitiator {

    /** 人工确认：信息科 / 质控岗在界面上点了「确认发布 / 确认废止」 */
    HUMAN_CONFIRM("人工确认"),

    /** 模型输出：语言模型或规则引擎派生出的草稿，只能落 提案 / 待确认 */
    MODEL_OUTPUT("模型输出"),

    /** 系统自动：例如回滚生成新版本后的状态落点 */
    SYSTEM("系统自动");

    private final String zh;

    TransitionInitiator(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /** 只有人工确认才能把口径推进到终态（已发布 / 已废止）。 */
    public boolean isHuman() {
        return this == HUMAN_CONFIRM;
    }
}
