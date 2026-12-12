package com.hospital.metricdict.ops;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 进程内实现。全部用 {@link AtomicLong} 累加，展开与列映射在服务里是并发跑的，
 * 用普通 long 累加会在并发下丢计数——丢掉的恰好是排障时最想看的那些数字。
 *
 * <p>命中率用「命中列数累计 / 总列数累计」而不是「每次运行命中率取平均」：
 * 前者对大批次更稳定，后者会让一次 3 列的小批次和一次 500 列的大批次等权。
 */
public final class InMemoryMetrics implements Metrics {

    private final AtomicLong expandRuns = new AtomicLong();
    private final AtomicLong expandLatencyTotalMs = new AtomicLong();

    private final AtomicLong mappingRuns = new AtomicLong();
    private final AtomicLong mappingColumnsTotal = new AtomicLong();
    private final AtomicLong mappingColumnsMapped = new AtomicLong();

    private final AtomicLong modelCalls = new AtomicLong();
    private final AtomicLong degradedModelCalls = new AtomicLong();

    private final AtomicLong pendingConfirmTotal = new AtomicLong();
    private volatile boolean terminologyReachable = false;

    @Override
    public void recordExpandLatency(long latencyMs) {
        if (latencyMs < 0) {
            return;
        }
        expandRuns.incrementAndGet();
        expandLatencyTotalMs.addAndGet(latencyMs);
    }

    @Override
    public void recordMappingRun(int totalColumns, int mappedColumns) {
        if (totalColumns <= 0) {
            return;
        }
        mappingRuns.incrementAndGet();
        mappingColumnsTotal.addAndGet(totalColumns);
        // 越界保护：调用方统计口径不一致时不能把命中率算成 >100%。
        int mapped = Math.max(0, Math.min(mappedColumns, totalColumns));
        mappingColumnsMapped.addAndGet(mapped);
    }

    @Override
    public void recordModelCall(String viewName, boolean degraded) {
        modelCalls.incrementAndGet();
        if (degraded) {
            degradedModelCalls.incrementAndGet();
        }
    }

    @Override
    public void setTerminologyReachable(boolean reachable) {
        this.terminologyReachable = reachable;
    }

    @Override
    public void setPendingConfirmCount(long count) {
        pendingConfirmTotal.set(Math.max(0L, count));
    }

    @Override
    public Snapshot snapshot() {
        long runs = expandRuns.get();
        long latencyAvg = runs == 0L ? 0L : expandLatencyTotalMs.get() / runs;
        long cols = mappingColumnsTotal.get();
        double hitRate = cols == 0L ? 0.0 : (double) mappingColumnsMapped.get() / cols;
        return new Snapshot(runs, latencyAvg, mappingRuns.get(), hitRate,
                modelCalls.get(), degradedModelCalls.get(),
                pendingConfirmTotal.get(), terminologyReachable);
    }

    /** 清零。运维切时段看指标时用；正常使用中不该调。 */
    public void reset() {
        expandRuns.set(0L);
        expandLatencyTotalMs.set(0L);
        mappingRuns.set(0L);
        mappingColumnsTotal.set(0L);
        mappingColumnsMapped.set(0L);
        modelCalls.set(0L);
        degradedModelCalls.set(0L);
        pendingConfirmTotal.set(0L);
        terminologyReachable = false;
    }

    /** 一行式看板摘要，进服务日志与 SSE 首屏。 */
    public String describe() {
        Snapshot s = snapshot();
        return "展开 %d 次/均 %d ms，映射 %d 次/命中率 %.1f%%，模型外发 %d 次(降级 %d)，"
                .formatted(s.expandRuns(), s.expandLatencyMsAvg(), s.mappingRuns(),
                        s.mappingHitRate() * 100.0, s.modelCalls(), s.degradedModelCalls())
                + "待确认 %d 条，术语服务%s".formatted(
                        s.pendingConfirmTotal(), s.terminologyReachable() ? "可达" : "不可达");
    }
}