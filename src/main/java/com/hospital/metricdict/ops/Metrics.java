package com.hospital.metricdict.ops;

/**
 * 运行指标。四个数，都是信息科每天真会问的：
 *
 * <ul>
 *   <li><b>口径展开耗时</b>——临床、医保、质控三头共用一张字典，展开慢了最先被抱怨；</li>
 *   <li><b>列映射命中率</b>——命中低说明别名表该补了，这是业务同事能直接改的活；</li>
 *   <li><b>待确认积压数</b>——这个数持续涨就意味着没人复核，等于字典在悄悄失效；</li>
 *   <li><b>术语服务可达性</b>——不可达时展开结果里有一部分候选名只能是编码。</li>
 * </ul>
 *
 * <p>刻意<b>不</b>提供 Micrometer / Prometheus 依赖。院内现网通常已经在跑一套指标栈，
 * 本产品再塞一套进去只会被运维嫌重。这里给的是一个极小的进程内接口：
 * 需要接指标栈时，运维在启动处挂一个实现类即可，业务代码一行不用改。
 *
 * <p>{@link #NOOP} 是必须提供的：单测与未配置指标的场景下，指标缺失不该把主流程拖垮。
 */
public interface Metrics {

    /** 记一次口径展开及其耗时。 */
    void recordExpandLatency(long latencyMs);

    /** 记一次列映射运行：总列数与其中达到阈值的列数。 */
    void recordMappingRun(int totalColumns, int mappedColumns);

    /** 记一次模型外发尝试，无论成功还是降级。 */
    void recordModelCall(String viewName, boolean degraded);

    /** 术语服务当前是否可达。 */
    void setTerminologyReachable(boolean reachable);

    /** 当前待确认口径条数（外部定期回填）。 */
    void setPendingConfirmCount(long count);

    /** 读回当前全部指标。 */
    Snapshot snapshot();

    /**
     * 全零快照。命中率与平均耗时在没有样本时给 0 而不是 NaN 或抛异常——
     * 看板要的是「还没跑」，不是「读不出来」。
     */
    record Snapshot(
            long expandRuns,
            long expandLatencyMsAvg,
            long mappingRuns,
            double mappingHitRate,
            long modelCalls,
            long degradedModelCalls,
            long pendingConfirmTotal,
            boolean terminologyReachable) {

        public static Snapshot empty() {
            return new Snapshot(0L, 0L, 0L, 0.0, 0L, 0L, 0L, false);
        }
    }

    /** 空实现：所有写入静默丢弃，读回全零。永不抛异常。 */
    Metrics NOOP = new Metrics() {
        @Override
        public void recordExpandLatency(long latencyMs) {
        }

        @Override
        public void recordMappingRun(int totalColumns, int mappedColumns) {
        }

        @Override
        public void recordModelCall(String viewName, boolean degraded) {
        }

        @Override
        public void setTerminologyReachable(boolean reachable) {
        }

        @Override
        public void setPendingConfirmCount(long count) {
        }

        @Override
        public Snapshot snapshot() {
            return Snapshot.empty();
        }
    };
}