package com.hospital.metricdict.mapping;

/**
 * 单列跨系统口径对齐的判定结果。
 *
 * <p>五种结果里，只有 {@link #MATCHED} 允许落绑定；其余四种都停在人这一侧，
 * 但停在人这一侧的原因完全不同，界面上必须分开说：
 *
 * <ul>
 *   <li>{@link #MATCHED} —— 唯一一条口径过阈值，可进入待确认草稿；</li>
 *   <li>{@link #CONFLICT} —— 同一列命中多条已发布口径，<b>系统不替人选</b>，转人工确认；</li>
 *   <li>{@link #UNDECIDED} —— 对端不可达 / 未配置 / 返回 {@code total=0}，
 *       「没查出来」和「查了但没结果」是两回事，此处一律未判定，<b>不得当成无映射</b>；</li>
 *   <li>{@link #BELOW_THRESHOLD} —— 查到了，但等价性证据不够（多为 {@code relatedto}/{@code inexact}），不自动挂载；</li>
 *   <li>{@link #NO_HIT} —— 四条路径与翻译都确实没命中，是真的没有对照关系。</li>
 * </ul>
 *
 * <p>{@link #UNDECIDED} 与 {@link #NO_HIT} 必须分开的原因很实际：
 * 两者如果合并成一个「挂不上」，信息科会去字典里补一条人工对照，而真实原因是对端服务当时连不通；
 * 对照补进去之后，对端恢复时会与这条人工对照冲突，且没人说得清哪条先来的。
 */
public enum AlignmentVerdict {

    /** 唯一口径且置信度过阈值，可进入待确认草稿。 */
    MATCHED("已对齐"),

    /** 同一列命中多条已发布口径，转人工确认，系统不自动择一。 */
    CONFLICT("跨系统口径冲突，待人工确认"),

    /** 对端不可达 / 未配置 / 返回空结果，本列未判定（不等于无映射）。 */
    UNDECIDED("未判定，待对端可用后重取"),

    /** 命中但等价性证据低于阈值，不自动挂载。 */
    BELOW_THRESHOLD("命中但等价性证据不足"),

    /** 各路径与翻译均无命中，确实无对照关系。 */
    NO_HIT("无对照关系");

    private final String zh;

    AlignmentVerdict(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /** 是否允许产出可落库的绑定。只有 {@link #MATCHED} 为真。 */
    public boolean bindable() {
        return this == MATCHED;
    }

    /** 是否需要人工介入（冲突确认 / 未判定补取 / 低证据复核）。 */
    public boolean needsHuman() {
        return this != MATCHED;
    }
}
