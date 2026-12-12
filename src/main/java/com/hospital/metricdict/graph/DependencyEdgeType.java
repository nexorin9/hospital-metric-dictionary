package com.hospital.metricdict.graph;

/**
 * 口径依赖边的来源分类。三类都要显式标注，不允许留空：
 *
 * <ul>
 *   <li>{@link #DECLARED} 登记时由口径管理员在 {@code declared_downstream} 里手工声明；</li>
 *   <li>{@link #DERIVED} 由派生规则跑出来的产出（规则指纹随边一起落库）；</li>
 *   <li>{@link #UNKNOWN} 来源说不清——从导入文件/外部接口带进来的下游编码，
 *       或指向一个本字典里根本没登记的口径。环判定时这类边照常参与遍历，
 *       但界面上要能一眼看出「这条依赖没有主」，便于人工核实。</li>
 * </ul>
 *
 * 不知道来源就默认 declared，是这套字典最容易出的错：口径管理员会以为
 * 依赖是登记时就定下的，实际上是某次导入带进来的。所以宁可显式标 unknown。
 */
public enum DependencyEdgeType {

    DECLARED("declared", "登记声明"),
    DERIVED("derived", "派生规则产出"),
    UNKNOWN("unknown", "来源不明");

    private final String wire;
    private final String zh;

    DependencyEdgeType(String wire, String zh) {
        this.wire = wire;
        this.zh = zh;
    }

    /** 落库与接口报文里的短标识。 */
    public String wire() {
        return wire;
    }

    public String zh() {
        return zh;
    }

    public static DependencyEdgeType fromWire(String v) {
        for (DependencyEdgeType t : values()) {
            if (t.wire.equalsIgnoreCase(v) || t.name().equalsIgnoreCase(v)) {
                return t;
            }
        }
        throw new IllegalArgumentException("未知的依赖边来源分类：" + v);
    }
}