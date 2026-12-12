package com.hospital.metricdict.unmapped;

import com.hospital.metricdict.mapping.UnmappedReason;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 一个报表视图的「挂不上的列」清单：与口径对照表分开成片，互不混排。
 *
 * <p>分开的原因很实际：口径对照表每一行都是一条院内认可的映射，可以直接拿去对账；
 * 清单每一行都是「还没结论」，两片混在一起时，导出件的下游一定会把清单行也当成映射来用。
 * 因此本片自带标题行与独立表头，并保留 {@code target_code} 空列作为肉眼可见的提醒。
 *
 * <p>不变量：
 * <ul>
 *   <li>所有 {@link UnmappedEntry#targetCode()} 恒为空——清单行不得成为映射来源；</li>
 *   <li>{@code entries.size() <= totalColumns}，两片清单按列三元组互斥；</li>
 *   <li>{@link #hasUndecided()} 为真时，下游不得把本清单整体读成「本视图无需口径」。</li>
 * </ul>
 */
public record UnmappedList(String viewName, List<UnmappedEntry> entries,
                           int totalColumns, double threshold) {

    public UnmappedList {
        if (viewName == null || viewName.isBlank()) {
            throw new IllegalArgumentException("视图名不得为空");
        }
        entries = entries == null ? List.of() : List.copyOf(entries);
        if (entries.size() > totalColumns) {
            throw new IllegalArgumentException("清单行数大于视图总列数，清单口径有误");
        }
        for (UnmappedEntry e : entries) {
            if (!e.triple().equals(e.viewName() + "#" + e.colOrdinal() + "#" + e.colName())) {
                throw new IllegalArgumentException("清单行三元组不自洽：" + e.colName());
            }
        }
    }

    public static UnmappedList empty(String viewName) {
        return new UnmappedList(viewName, List.of(), 0, 0.0);
    }

    public int size() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** 按原因分组的条数，供界面区块画分布、供导出件自查。 */
    public Map<UnmappedReason, Integer> reasonCounts() {
        Map<UnmappedReason, Integer> counts = new EnumMap<>(UnmappedReason.class);
        for (UnmappedReason r : UnmappedReason.values()) {
            counts.put(r, 0);
        }
        for (UnmappedEntry e : entries) {
            counts.merge(e.reason(), 1, Integer::sum);
        }
        return counts;
    }

    /** 本清单中是否有「未判定」列——有则本视图不算跑完。 */
    public boolean hasUndecided() {
        return entries.stream().anyMatch(e -> !e.decided());
    }

    /** 禁止兜底的清单级断言：任何一行带出目标口径都算失败。 */
    public void assertNoTargetCode() {
        for (UnmappedEntry e : entries) {
            if (!e.targetCode().isEmpty()) {
                throw new IllegalStateException("挂不上的列不得带出目标口径：" + e.colName());
            }
        }
    }

    /** 界面区块标题，与口径对照表标题措辞刻意区分。 */
    public String sectionTitle() {
        return "挂不上的列（未挂载列 · 不含口径判定结果）";
    }
}