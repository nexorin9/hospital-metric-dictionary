package com.hospital.metricdict.metrics;

/**
 * 运行摘要的五个指标位。
 *
 * <p>封闭枚举，界面按这五行渲染，不允许业务侧自造指标混进摘要——否则「运行摘要」就会退化成
 * 一张没人知道口径的表。每一行固定三件事：<b>显示名（院内口语）、单位、取数方式</b>。
 *
 * <p>{@link Origin} 区分两类取数方式，这个区分是本枚举存在的理由：
 * <ul>
 *   <li>{@link Origin#RECORDED}：<b>记录型</b>，由业务主路径在发生时写进 {@link Metrics}。
 *       展开耗时、映射命中率属于这一类——它们只在真的展开过一次、真的匹配过一次之后才有意义，
 *       没人跑的时候应该是「本次尚未产生」而不是 0。</li>
 *   <li>{@link Origin#SAMPLED}：<b>采样型</b>，读摘要那一刻现场取。
 *       待确认条数、重放队列积压属于这一类：它们随时在变，缓存一个数反而会给出过期的结论。</li>
 * </ul>
 */
public enum RuntimeMetricKey {

    /** 展开耗时：进程启动以来累计毫秒，与 {@link #EXPAND_COUNT} 一起看才有意义。 */
    EXPAND_DURATION_MS("expand.duration_ms", "展开耗时", "毫秒（累计）", Origin.RECORDED),

    /** 展开次数：累计展开过多少句诉求，是上面那个耗时的分母。 */
    EXPAND_COUNT("expand.count", "展开次数", "次（累计）", Origin.RECORDED),

    /** 映射命中率：已挂上口径的列数 ÷ 本批参与匹配的列数。 */
    MAPPING_HIT_RATE("mapping.hit_rate", "映射命中率", "%", Origin.RECORDED),

    /** 待确认条数：本批还等着统计员点确认的列数。 */
    PENDING_CONFIRM_COUNT("pending.confirm_count", "待确认条数", "条", Origin.SAMPLED),

    /** 术语服务可达性：院内 FHIR 术语服务这一轮探通没有。 */
    TERMINOLOGY_REACHABILITY("terminology.reachability", "术语服务可达性", "", Origin.SAMPLED),

    /** 重放队列积压：写回院内主数据失败后还挂着待重放的条数。 */
    REPLAY_QUEUE_BACKLOG("replay.queue_backlog", "重放队列积压", "条", Origin.SAMPLED);

    /** 摘要里固定展示的五个指标位（{@link #EXPAND_COUNT} 作为展开耗时的配套分母随行显示）。 */
    public static final java.util.List<RuntimeMetricKey> SUMMARY_ROWS = java.util.List.of(
            EXPAND_DURATION_MS, MAPPING_HIT_RATE, PENDING_CONFIRM_COUNT,
            TERMINOLOGY_REACHABILITY, REPLAY_QUEUE_BACKLOG);

    /** 取数方式。 */
    public enum Origin {
        /** 由业务主路径在发生时写进 {@link Metrics}；本轮没跑过就是「未产出」。 */
        RECORDED,
        /** 读摘要时现场取；取不到时该行显示占位而不是报错。 */
        SAMPLED
    }

    private final String key;
    private final String label;
    private final String unit;
    private final Origin origin;

    RuntimeMetricKey(String key, String label, String unit, Origin origin) {
        this.key = key;
        this.label = label;
        this.unit = unit;
        this.origin = origin;
    }

    /** 注册进 {@link Metrics} 时用的键。 */
    public String key() {
        return key;
    }

    /** 界面显示名（中文，院内口语）。 */
    public String label() {
        return label;
    }

    /** 单位；无单位时为空串。 */
    public String unit() {
        return unit;
    }

    public Origin origin() {
        return origin;
    }

    /** 该指标位取数失败时页面上显示的占位文案，而不是 0。 */
    public String placeholder() {
        return "暂不可用";
    }
}
