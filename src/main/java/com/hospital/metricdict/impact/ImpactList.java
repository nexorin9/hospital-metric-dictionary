package com.hospital.metricdict.impact;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一条现行口径的变更影响清单。
 *
 * <p>三类边分列存放，而不是拍平成一条流水：登记声明与派生规则产出是两种不同的依据，
 * 改口径前评审时「谁登记的」和「哪条规则推出来的」要分开看，分列之后界面直接出两栏、
 * 导出直接出两列，无需再按来源过滤一遍。
 *
 * @param caliberCode      被改动口径的编码
 * @param caliberName      被改动口径的名称
 * @param declared         登记声明边（caliber.declared_downstream）
 * @param derived          派生规则产出边，各自带规则指纹与规则说明
 * @param unknown          来源不明边（指向未登记口径等），单列、不混入前两栏
 * @param originInCycle    被改动口径本身是否处在依赖环里
 * @param originCycleCodes 被改动口径所在环的完整清单；不在环里为空
 */
public record ImpactList(String caliberCode,
                         String caliberName,
                         List<ImpactEntry> declared,
                         List<ImpactEntry> derived,
                         List<ImpactEntry> unknown,
                         boolean originInCycle,
                         List<String> originCycleCodes) {

    public ImpactList {
        declared = List.copyOf(declared);
        derived = List.copyOf(derived);
        unknown = List.copyOf(unknown);
        originCycleCodes = originCycleCodes == null ? List.of() : List.copyOf(originCycleCodes);
    }

    /** 清单全部条目（分列前的全集），导出与计数一律以它为准。 */
    public List<ImpactEntry> entries() {
        List<ImpactEntry> all = new ArrayList<>(declared.size() + derived.size() + unknown.size());
        all.addAll(declared);
        all.addAll(derived);
        all.addAll(unknown);
        return List.copyOf(all);
    }

    public int size() {
        return declared.size() + derived.size() + unknown.size();
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    /** 直接下游（第一层）条目。 */
    public List<ImpactEntry> directEntries() {
        return entries().stream().filter(ImpactEntry::isDirect).toList();
    }

    /** 二级下游（第二层）条目。 */
    public List<ImpactEntry> secondEntries() {
        return entries().stream().filter(ImpactEntry::isSecondLevel).toList();
    }

    public Set<String> directDownstreamCodes() {
        return codesOf(directEntries());
    }

    public Set<String> secondDownstreamCodes() {
        return codesOf(secondEntries());
    }

    /** 环内受影响口径的条目——改口径前必须先看这一栏。 */
    public List<ImpactEntry> inCycleEntries() {
        return entries().stream().filter(ImpactEntry::inCycle).toList();
    }

    public boolean hasInCycleDownstream() {
        return !inCycleEntries().isEmpty();
    }

    /** 派生规则指纹清单（去重、按出现顺序），评审时逐个回到规则原文核对。 */
    public Set<String> ruleFingerprints() {
        Set<String> fps = new LinkedHashSet<>();
        for (ImpactEntry e : derived) {
            if (!e.ruleFingerprint().isBlank()) {
                fps.add(e.ruleFingerprint());
            }
        }
        return Collections.unmodifiableSet(fps);
    }

    /**
     * 编码集合，保留清单里的出现顺序：这份清单是拿去和别人逐条核对的，
     * 两次打开若顺序不同，就没法说「照着上一份核」。
     */
    private static Set<String> codesOf(List<ImpactEntry> entries) {
        Set<String> codes = new LinkedHashSet<>();
        for (ImpactEntry e : entries) {
            codes.add(e.caliberCode());
        }
        return Collections.unmodifiableSet(codes);
    }
}
