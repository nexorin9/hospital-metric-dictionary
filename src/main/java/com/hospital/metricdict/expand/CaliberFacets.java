package com.hospital.metricdict.expand;

import java.time.LocalDate;
import java.util.List;

/**
 * 展开表达式的口径语义：层级、时间窗、排除条件三类筛选面。
 *
 * <p>三类可各自出现、也可组合；组合语义是「与」——
 * 候选口径须同时满足层级归属、时间窗重叠、未命中排除词，才进入候选集。
 *
 * @param scope      表达式形态名（并列形态为空串，嵌套形态如 {@code descendants}）
 * @param level      口径层级：候选口径需在该层级节点的子树内；可空
 * @param windowFrom 时间窗起日；可空
 * @param windowTo   时间窗止日（含当日）；可空表示不限
 * @param exclusions 排除词：口径原文/名称命中任一即剔除
 */
public record CaliberFacets(String scope, String level, LocalDate windowFrom, LocalDate windowTo, List<String> exclusions) {

    public CaliberFacets {
        exclusions = List.copyOf(exclusions);
    }

    public boolean hasLevel() {
        return level != null && !level.isBlank();
    }

    public boolean hasWindow() {
        return windowFrom != null || windowTo != null;
    }

    public boolean hasExclusions() {
        return !exclusions.isEmpty();
    }

    /**
     * 时间窗与口径生效期间是否重叠。
     * 口径生效期缺失止日视为「长期有效」，止日缺失的窗口同样按开区间处理。
     */
    public boolean overlapsWindow(LocalDate effectiveFrom, LocalDate effectiveTo) {
        if (!hasWindow()) {
            return true;
        }
        LocalDate start = effectiveFrom == null ? null : effectiveFrom;
        LocalDate end = effectiveTo;
        if (start != null && windowTo != null && start.isAfter(windowTo)) {
            return false;
        }
        if (end != null && windowFrom != null && end.isBefore(windowFrom)) {
            return false;
        }
        return true;
    }
}