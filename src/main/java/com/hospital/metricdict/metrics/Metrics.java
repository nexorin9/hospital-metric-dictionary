package com.hospital.metricdict.metrics;

import java.util.Collections;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 运行指标的注册与读取口。
 *
 * <p>源产品把这条抽象放在 {@code commons} 里，定位是「一个极小的注册/读取口，
 * 便于适配任意指标采集框架或库」：业务代码只调 {@link #withMetric(String, Object, BiFunction)}
 * 记账，要导出到哪套采集体系（进程内 Map、Prometheus 端点、日志埋点）由实现决定。
 * 本产品沿用这层结构，而不是把「记指标」写成散落各处的静态计数器：
 * 散落的计数器在测试里清不干净，在降级部署里也关不掉。
 *
 * <p>三条约定：
 * <ol>
 *   <li><b>只读不写</b>：指标只描述服务运行状况，<b>不参与任何业务状态推进</b>。
 *       口径发布、写回重放一律不看指标，指标写失败也不影响业务结果。</li>
 *   <li><b>同键按合并函数累加</b>：{@code withMetric} 带一个合并函数，
 *       首次出现时写入，之后每次用该函数与旧值合并（计数求和、耗时求和、成功率取最新）。</li>
 *   <li><b>{@link #NOOP} 是可用的默认实现</b>：不配置采集时业务代码照样能调，
 *       空注册、空读取都不抛错。这样「没开指标」是一种部署形态，而不是一种错误。</li>
 * </ol>
 */
public interface Metrics {

    /** 空实现：不记账、读取恒为空 map。任何情况下都不抛错。 */
    Metrics NOOP = new Metrics() {

        @Override
        public <T> void withMetric(String metricKey, T value, BiFunction<T, T, T> merge) {
            // 空实现刻意不校验参数：降级部署下指标口不该成为新的故障源。
        }

        @Override
        public Map<String, Object> getMeasurements() {
            return Collections.emptyMap();
        }
    };

    /** 整数计数累加（新增待确认条数、批次展开次数等）。 */
    default void withIntegerMetric(String metricKey, Integer value) {
        withMetric(metricKey, value, Integer::sum);
    }

    /** 长整型累加（累计耗时毫秒、重放队列峰值等）。 */
    default void withLongMetric(String metricKey, Long value) {
        withMetric(metricKey, value, Long::sum);
    }

    /**
     * 记一次值。
     *
     * @param metricKey 指标键（见 {@link RuntimeMetricKey}）
     * @param value     本次要并入的值；{@code null} 视为本次无数据，<b>不记账也不抛错</b>
     * @param merge     合并函数：{@code (旧值, 新值) -> 合并后}
     */
    <T> void withMetric(String metricKey, T value, BiFunction<T, T, T> merge);

    /** 读回当前全部指标；键为指标键，值为该键最后一次合并后的对象。 */
    Map<String, Object> getMeasurements();
}
