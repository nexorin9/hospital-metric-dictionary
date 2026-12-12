package com.hospital.metricdict.bench;

import java.util.Arrays;
import java.util.List;

/**
 * 一组耗时样本的分位统计。
 *
 * <p>基准只看 P50 与 P95：P50 说明「常态有多快」，P95 说明「最慢的那几次用户
 * 会等多久」。平均值会被偶发的 GC 与 JIT 首轮编译带偏，所以不作为验收依据。
 */
public final class LatencyStats {

    private final long[] samplesNanos;

    private LatencyStats(long[] samplesNanos) {
        this.samplesNanos = samplesNanos;
    }

    /** 按传入样本统计，不保留原始顺序（分位数与顺序无关）。 */
    public static LatencyStats of(long... samplesNanos) {
        if (samplesNanos == null || samplesNanos.length == 0) {
            throw new IllegalArgumentException("没有耗时样本，分位数无从谈起");
        }
        long[] copy = samplesNanos.clone();
        Arrays.sort(copy);
        return new LatencyStats(copy);
    }

    public int count() {
        return samplesNanos.length;
    }

    /** 最快的一次，毫秒保留三位小数。 */
    public double minMs() {
        return toMs(samplesNanos[0]);
    }

    /** 最慢的一次，毫秒保留三位小数。 */
    public double maxMs() {
        return toMs(samplesNanos[samplesNanos.length - 1]);
    }

    /** 中位数。近似取第 {@code ceil(0.5n)} 个样本，不做插值——报告里的数字要能复算。 */
    public double p50Ms() {
        return toMs(percentile(50));
    }

    /** P95。近似取第 {@code ceil(0.95n)} 个样本。 */
    public double p95Ms() {
        return toMs(percentile(95));
    }

    private long percentile(int pct) {
        int idx = (int) Math.ceil(pct / 100.0 * samplesNanos.length) - 1;
        return samplesNanos[Math.min(Math.max(idx, 0), samplesNanos.length - 1)];
    }

    /** 毫秒保留三位小数，报告里横向对齐用。 */
    public static double toMs(long nanos) {
        return Math.round(nanos / 1000.0) / 1000.0;
    }

    /** 三位小数的中位数/P95 一行文案，供日志与报告复用。 */
    public String summary() {
        return "P50=" + p50Ms() + "ms，P95=" + p95Ms() + "ms（n=" + count() + "，最快 "
                + minMs() + "ms，最慢 " + maxMs() + "ms）";
    }

    /** 供报告渲染的六元组。 */
    public List<Double> asRow() {
        return List.of(minMs(), p50Ms(), p95Ms(), maxMs(), (double) count(), 0.0);
    }
}