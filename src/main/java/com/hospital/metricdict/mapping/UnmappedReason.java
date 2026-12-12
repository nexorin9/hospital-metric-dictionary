package com.hospital.metricdict.mapping;

/**
 * 挂不上的原因。三种都要进清单，三种都<b>不许</b>被最近邻兜底：
 *
 * <ul>
 *   <li>{@link #NO_HIT} —— 精确/别名/模式/已发布映射四条路径全都没命中。</li>
 *   <li>{@link #BELOW_THRESHOLD} —— 命中了但置信度低于阈值，说明「像，但不够格」。</li>
 *   <li>{@link #AMBIGUOUS} —— 两条及以上口径并列最高分，系统不替人选。</li>
 * </ul>
 *
 * <p>三种里没有第四种「差不多先挂着」。报表口径对照宁可留空等人补，
 * 也不能让一个猜出来的映射被下游当成确认过的口径用。
 */
public enum UnmappedReason {

    NO_HIT("四条路径均未命中"),
    BELOW_THRESHOLD("命中但低于置信度阈值"),
    AMBIGUOUS("多条口径并列最高分，需人工择一"),
    UNDECIDED("对端不可用或未返回结果，本列未判定，不得当作无映射");

    private final String zh;

    UnmappedReason(String zh) {
        this.zh = zh;
    }

    public String zh() {
        return zh;
    }

    /**
     * 是否属于「没判定」而非「判定为无」。
     *
     * <p>只有 {@link #NO_HIT} 才允许下游据此认定该列无需口径；
     * {@link #UNDECIDED} 下游必须停下等对端恢复后重取，否则一次服务抖动就会永久留下一个空口径。
     */
    public boolean decided() {
        return this != UNDECIDED;
    }
}
