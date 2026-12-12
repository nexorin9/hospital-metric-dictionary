package com.hospital.metricdict.metrics;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * 一次「运行摘要」取数的结果。
 *
 * <p>它是给界面看的：五行指标，一行都不能少。取不到的那几行 {@link Row#available()} 为 {@code false}、
 * {@link Row#value()} 落 {@link RuntimeMetricKey#placeholder()}，并在 {@link Row#note()} 里写明原因，
 * <b>绝不落 0</b>——「重放队列积压 0」和「没连上数据库所以没数」是两回事，
 * 在科室会上被当成同一个结论会直接导致漏查。
 *
 * @param collectedAt 取数时刻；界面上标「截至几点几分」
 * @param rows        五行摘要，顺序固定为 {@link RuntimeMetricKey#SUMMARY_ROWS}
 * @param degraded    是否存在取不到的行；为 {@code true} 时页面顶部给出降级提示条
 * @param notice      降级说明（无降级时为空串）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RuntimeSummary(Instant collectedAt, List<Row> rows, boolean degraded, String notice) {

    public RuntimeSummary {
        rows = List.copyOf(rows);
    }

    /**
     * 摘要里的一行。
     *
     * @param key       指标位
     * @param label     显示名
     * @param unit      单位（无单位为空串）
     * @param origin    取数方式（记录型 / 采样型）
     * @param available 是否取到；{@code false} 时 {@code value} 为占位文案
     * @param value     <b>已格式化好、可直接上屏</b>的取值文本
     * @param note      补充说明：记录型写配套计数，采样型写「为什么取不到」
     */
    public record Row(RuntimeMetricKey key,
                      String label,
                      String unit,
                      RuntimeMetricKey.Origin origin,
                      boolean available,
                      String value,
                      String note) {

        /** 上屏时值那一格是否要按「取不到」样式渲染（灰字，不用红色报错块）。 */
        public boolean isPlaceholder() {
            return !available;
        }

        public String placeholderText() {
            return key.placeholder();
        }
    }
}
