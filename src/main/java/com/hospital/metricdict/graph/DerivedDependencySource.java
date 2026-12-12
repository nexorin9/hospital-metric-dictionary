package com.hospital.metricdict.graph;

import java.util.List;

/**
 * 派生依赖的来源口。派生规则跑完一批口径后，由它交出这一批产出的
 * 「派生依赖边」；每条边带规则指纹，便于事后追溯是哪条规则连出来的。
 *
 * <p>本轮（口径依赖图与环阻断）先落定这个接口与图侧的接线：
 * 派生规则流水线尚未接入时，实现返回空列表即可——声明边照样成图、照样检环。
 * 接口在这里是为了让「规则产出」与「登记声明」两类边走同一条图，
 * 而不是各自维护一套环检测。
 */
public interface DerivedDependencySource {

    /**
     * @return 派生规则产出的依赖边；无产出时返回空列表（不得返回 {@code null}）
     */
    List<DependencyEdge> derivedEdges();

    /** 无派生依赖时的空实现。 */
    static DerivedDependencySource none() {
        return List::of;
    }
}