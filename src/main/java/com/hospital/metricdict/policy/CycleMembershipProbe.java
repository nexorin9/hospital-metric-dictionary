package com.hospital.metricdict.policy;

import com.hospital.metricdict.graph.DependencyCycleGuard;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 环归属探针：判断某个口径编码当前是否落在依赖环里。
 *
 * <p>抽成接口是为了让分流服务不必自己重建依赖图——图的构建是 {@link DependencyCycleGuard}
 * 的职责，它每次按当前字典重建。这里只取结论。
 */
@FunctionalInterface
public interface CycleMembershipProbe {

    boolean inCycle(String caliberCode);

    /** 从不出环（无依赖图的只读场景）。 */
    static CycleMembershipProbe none() {
        return code -> false;
    }

    /** 按给定编码集合判定，集合为空即视为从不出环。 */
    static CycleMembershipProbe of(Set<String> codesInCycle) {
        Set<String> set = codesInCycle == null ? Set.of() : Set.copyOf(codesInCycle);
        return code -> code != null && set.contains(code);
    }

    /** 直接问依赖环守卫；守卫为 null 时等价于无环。 */
    static CycleMembershipProbe from(DependencyCycleGuard guard) {
        if (guard == null) {
            return none();
        }
        return code -> {
            if (code == null) {
                return false;
            }
            List<String> cycle = guard.inspect().cycleOf(code);
            return cycle != null && !cycle.isEmpty();
        };
    }

    /** 批量取环内编码，供分箱视图按「环内/非环内」对照。 */
    default Set<String> inCycleOf(List<String> caliberCodes) {
        Set<String> out = new LinkedHashSet<>();
        if (caliberCodes != null) {
            for (String c : caliberCodes) {
                if (inCycle(c)) {
                    out.add(c);
                }
            }
        }
        return out;
    }
}