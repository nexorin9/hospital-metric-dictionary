package com.hospital.metricdict.metrics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 组装「运行摘要」。
 *
 * <p>这里是本轮指标口唯一允许出异常被吞掉的地方，而且吞得有边界：
 * <b>任何一个指标位取数失败，最多让那一行显示「暂不可用」，绝不冒泡成 5xx</b>。
 * 理由是使用场景——信息科是开着这个页面开科务会的，摘要页崩了等于整场会开不下去，
 * 而「这五行里第 3 行没取到」是可以在会上口头讲清楚的。
 *
 * <p>取数分两类（见 {@link RuntimeMetricKey.Origin}）：
 * <ul>
 *   <li>记录型：从 {@link Metrics#getMeasurements()} 读。没有键 = 「本轮还没跑过」，
 *       不是 0；这两个指标不配采集（{@link Metrics#NOOP}）时也走同一条分支。</li>
 *   <li>采样型：调用 {@link Gauge} 现场取。Gauge 自己负责给出「取不到」的原因，
 *       这里只负责接住它没接住的那类意外（超时、连接失败、抛错）。</li>
 * </ul>
 */
public final class RuntimeSummaryService {

    /** 采样型指标的现场取数口；返回 {@link GaugeResult#unavailable(String)} 表示取不到并说明原因。 */
    @FunctionalInterface
    public interface Gauge {
        GaugeResult read();
    }

    /**
     * 一次采样结果。
     *
     * @param available 是否取到
     * @param value     上屏取值（{@code available=false} 时可为空串）
     * @param note      说明：取到时写口径/时间点，取不到时写原因
     */
    public record GaugeResult(boolean available, String value, String note) {

        public static GaugeResult ok(String value, String note) {
            return new GaugeResult(true, value == null ? "" : value, note == null ? "" : note);
        }

        public static GaugeResult unavailable(String note) {
            return new GaugeResult(false, "", note == null || note.isBlank() ? "未配置或取数失败" : note);
        }

        /** 空（Optional）读取的便捷出口。 */
        public static GaugeResult from(Optional<?> value, String format) {
            if (value.isEmpty() || value.get() == null) {
                return unavailable(null);
            }
            Object v = value.get();
            String text = (format == null || format.isBlank()) ? String.valueOf(v) : format.formatted(v);
            return ok(text, null);
        }
    }

    /**
     * 依赖「当前视图」的取数口：待确认条数说的是<b>这一批</b>的待确认，不是全院待确认，
     * 所以它必须带上页面上的 {@code view} 参数；没带视图就取不到，不拿全院数糊上来。
     */
    @FunctionalInterface
    public interface ViewGauge {
        GaugeResult read(String view);
    }

    private final Metrics metrics;
    private final Map<RuntimeMetricKey, Gauge> gauges;
    private final Map<RuntimeMetricKey, ViewGauge> viewGauges;
    private final Clock clock;

    public RuntimeSummaryService(Metrics metrics, Map<RuntimeMetricKey, Gauge> gauges) {
        this(metrics, gauges, Map.of(), Clock.systemDefaultZone());
    }

    public RuntimeSummaryService(Metrics metrics,
                                 Map<RuntimeMetricKey, Gauge> gauges,
                                 Map<RuntimeMetricKey, ViewGauge> viewGauges,
                                 Clock clock) {
        this.metrics = metrics == null ? Metrics.NOOP : metrics;
        this.gauges = new EnumMap<>(RuntimeMetricKey.class);
        if (gauges != null) {
            this.gauges.putAll(gauges);
        }
        this.viewGauges = new EnumMap<>(RuntimeMetricKey.class);
        if (viewGauges != null) {
            this.viewGauges.putAll(viewGauges);
        }
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    /** 取一次不带视图的摘要（主屏嵌入块用）。永不抛错。 */
    public RuntimeSummary summary() {
        return summary(null);
    }

    /**
     * 取一次摘要。
     *
     * @param view 当前报表视图名；用于取「本批待确认条数」，可为空（此时该行显示未配置/未产出）
     */
    public RuntimeSummary summary(String view) {
        Map<String, Object> recorded = readRecorded();
        List<RuntimeSummary.Row> rows = new ArrayList<>(RuntimeMetricKey.SUMMARY_ROWS.size());
        List<String> reasons = new ArrayList<>();
        for (RuntimeMetricKey key : RuntimeMetricKey.SUMMARY_ROWS) {
            RuntimeSummary.Row row = key.origin() == RuntimeMetricKey.Origin.RECORDED
                    ? recordedRow(key, recorded)
                    : sampledRow(key, view);
            rows.add(row);
            if (!row.available()) {
                reasons.add(key.label() + "：" + (row.note().isBlank() ? row.value() : row.note()));
            }
        }
        boolean degraded = !reasons.isEmpty();
        String notice = degraded
                ? "部分指标取不到，以下行显示「暂不可用」，请对照原因排查后再据此判断运行情况。"
                : "";
        return new RuntimeSummary(clock.instant(), rows, degraded, notice);
    }

    private Map<String, Object> readRecorded() {
        try {
            Map<String, Object> snapshot = metrics.getMeasurements();
            return snapshot == null ? Map.of() : snapshot;
        } catch (RuntimeException ex) {
            // 采集实现自己抛了（如导出到外部系统失败）：记录型指标整组显示未产出，不影响其余三行。
            return Map.of();
        }
    }

    private RuntimeSummary.Row recordedRow(RuntimeMetricKey key, Map<String, Object> recorded) {
        return switch (key) {
            case EXPAND_DURATION_MS -> {
                Long duration = longOf(recorded.get(key.key()));
                Long count = longOf(recorded.get(RuntimeMetricKey.EXPAND_COUNT.key()));
                if (duration == null) {
                    yield placeholder(key, "本轮还没有跑过口径展开");
                }
                yield new RuntimeSummary.Row(key, key.label(), key.unit(), key.origin(), true,
                        duration + " 毫秒",
                        count == null ? "累计耗时（未记录展开次数）" : "累计 " + count + " 次");
            }
            case MAPPING_HIT_RATE -> {
                Double rate = doubleOf(recorded.get(key.key()));
                if (rate == null) {
                    yield placeholder(key, "本轮还没有跑过列映射");
                }
                if (rate < 0 || rate > 1) {
                    // 记录方按 0~1 的比例写进来（见 DeterministicMatcher.recordHitRate）。
                    // 越界说明记录方把百分数当比例写了：这种数上屏会变成「8640%」，
                    // 宁可在科务会上显示占位让人去查代码，也不能显示一个看着精确的错数。
                    yield placeholder(key, "命中率读数 " + rate + " 超出 0~1，请检查记录方是否写成了百分数");
                }
                yield new RuntimeSummary.Row(key, key.label(), key.unit(), key.origin(), true,
                        formatPercent(rate), "已挂上口径的列数 ÷ 参与匹配的列数");
            }
            default -> placeholder(key, "该指标位不支持记录型取值");
        };
    }

    private RuntimeSummary.Row sampledRow(RuntimeMetricKey key, String view) {
        GaugeResult result = readSampled(key, view);
        if (result == null || !result.available() || result.value().isBlank()) {
            return placeholder(key, result == null ? "取数未返回结果" : result.note());
        }
        return new RuntimeSummary.Row(key, key.label(), key.unit(), key.origin(), true,
                result.value(), result.note());
    }

    private GaugeResult readSampled(RuntimeMetricKey key, String view) {
        ViewGauge viewGauge = viewGauges.get(key);
        if (viewGauge != null) {
            if (view == null || view.isBlank()) {
                return GaugeResult.unavailable("页面未指定报表视图名，这一行取不到");
            }
            try {
                GaugeResult result = viewGauge.read(view);
                return result == null ? GaugeResult.unavailable("取数未返回结果") : result;
            } catch (RuntimeException | LinkageError ex) {
                return GaugeResult.unavailable("取数失败：" + reasonOf(ex));
            }
        }
        Gauge gauge = gauges.get(key);
        if (gauge == null) {
            return GaugeResult.unavailable("未配置该指标的数据源");
        }
        try {
            GaugeResult result = gauge.read();
            return result == null ? GaugeResult.unavailable("取数未返回结果") : result;
        } catch (RuntimeException | LinkageError ex) {
            // 连接失败、超时、驱动缺失都在这里被接住：这行显示占位，页面仍是 200。
            return GaugeResult.unavailable("取数失败：" + reasonOf(ex));
        }
    }

    private static String reasonOf(Throwable ex) {
        String message = ex.getMessage();
        return (message == null || message.isBlank()) ? ex.getClass().getSimpleName() : message;
    }

    private static RuntimeSummary.Row placeholder(RuntimeMetricKey key, String note) {
        return new RuntimeSummary.Row(key, key.label(), key.unit(), key.origin(), false,
                key.placeholder(), note == null ? "" : note);
    }

    private static Long longOf(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof CharSequence cs) {
            try {
                return Long.parseLong(cs.toString().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Double doubleOf(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof CharSequence cs) {
            try {
                return Double.parseDouble(cs.toString().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 命中率上屏：<b>入参是 0~1 的比例，出参是百分数</b>。
     *
     * <p>契约写在方法上，因为记录方（{@link com.hospital.metricdict.mapping.DeterministicMatcher#recordHitRate}）
     * 记的正是 {@code 命中列数 ÷ 参与匹配列数} 这个比例，不是百分数。约定一旦在两头对不上，
     * 页面上就会出现「75% 显示成 0.8%」这种错数——它看着还像个数，最难被当场发现。
     *
     * <p>按一位小数上屏：{@code 0.864 → 86.4%}；整数值不拖尾零：{@code 1.0 → 100%}。
     */
    static String formatPercent(double rate) {
        BigDecimal rounded = BigDecimal.valueOf(rate * 100)
                .setScale(1, RoundingMode.HALF_UP)
                .stripTrailingZeros();
        return rounded.toPlainString() + "%";
    }
}