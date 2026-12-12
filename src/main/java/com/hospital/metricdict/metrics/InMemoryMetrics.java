package com.hospital.metricdict.metrics;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

/**
 * 进程内指标实现（本轮交付形态：常驻服务 + 浏览器界面）。
 *
 * <p>本服务是<b>单进程常驻</b>的，科务会看的是「这台机器现在跑得怎么样」，
 * 指标不需要跨进程聚合，落一份 {@link ConcurrentHashMap} 就够；
 * 真要接到院内的采集体系，实现同一个 {@link Metrics} 接口换掉即可，业务侧调用一行不改。
 *
 * <p>两个刻意的取舍：
 * <ul>
 *   <li><b>记录型指标没有「归零」语义</b>。累计耗时、累计命中率算的是进程启动以来的总和，
 *       界面上必须连同「取数次数」一起显示，否则一个跑了两天的进程和一个刚起的进程没法比。</li>
 *   <li><b>读回的是快照副本</b>，不是内部 map 本身。界面线程遍历指标的同时，
 *       跑批线程可能正在写；返回不可变副本，读到的就是读那一刻的一致状态。</li>
 * </ul>
 */
public final class InMemoryMetrics implements Metrics {

    private final Map<String, Object> values = new ConcurrentHashMap<>();

    @Override
    public <T> void withMetric(String metricKey, T value, BiFunction<T, T, T> merge) {
        if (metricKey == null || metricKey.isBlank() || value == null || merge == null) {
            // 空键/空值/无合并函数都是调用方的疏忽，不是运行故障：
            // 指标记不上不该让一次展开或一次确认失败，故静默跳过并在读回时表现为「无此项」。
            return;
        }
        values.merge(metricKey, value, (old, incoming) -> merged(merge, old, incoming));
    }

    /**
     * 合并时把「合并不上」也吃掉，只丢这一次注册。
     *
     * <p>两种合并不上：同一个键前后写进不同类型的值（{@code 1} 之后写 {@code "x"}，
     * 合并函数里的强转就炸），以及合并函数自己返回 {@code null}（{@code merge} 不允许
     * 往 {@link ConcurrentHashMap} 里塞 null，否则整次注册抛 NPE）。
     *
     * <p>两种都按<b>保留最近一次</b>处理。理由与本类的定位一致：指标出口没有资格把一次
     * 展开、一次列匹配或一次确认搞失败；剩下的「到底该累加还是该覆盖」由记录方写清楚合并函数
     * 来表达，注册表不替它猜。
     */
    @SuppressWarnings("unchecked")
    private static <T> T merged(BiFunction<T, T, T> merge, Object old, Object incoming) {
        try {
            T value = merge.apply((T) old, (T) incoming);
            return value == null ? (T) incoming : value;
        } catch (RuntimeException ex) {
            return (T) incoming;
        }
    }

    @Override
    public Map<String, Object> getMeasurements() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    /** 当前已记录的键数；界面用它提示「本轮还没跑过展开」。 */
    public int size() {
        return values.size();
    }
}
