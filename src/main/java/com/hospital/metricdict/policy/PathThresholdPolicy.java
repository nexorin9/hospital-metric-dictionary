package com.hospital.metricdict.policy;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.MatchPath;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 按匹配路径分档的置信度阈值表（核心模块③的分流策略）。
 *
 * <p><b>为什么不能只有一个阈值</b>：{@link MatchPath#EXACT} 是逐字相等，命中就是命中，
 * 0.95 分往下掉一档就不该再要人看；{@link MatchPath#PATTERN} 靠单位/时间窗/字符类型加分，
 * 本来就常落在 0.55–0.85 之间，若与精确路径共用一条 0.90 的线，模式路径会被整体清空，
 * 界面上「挂不上的列」就永远只剩系统从来没打算采信的证据。
 * 反过来若把线压到 0.40 放四路共用，精确命中与模式猜测又混在一张表里，复核的人分不出轻重。
 * 所以阈值必须跟着路径走，而不是跟着系统走。
 *
 * <p><b>已发布映射与精确同档</b>：ConceptMap 是院内已发布的跨系统对照制品，
 * 它由院内维护者逐条确认过，证据强度与逐字相等同级，故取同一档阈值。
 *
 * <p>本对象不可变：改阈值一律产生新实例（{@link #withThreshold}），
 * 生效时间与前后值由 {@link ThresholdPolicyAuditRepository} 记录，
 * 保证「昨天那批报表为什么放行了」有据可查。
 */
public final class PathThresholdPolicy {

    /** 精确路径默认阈值。低于逐字相等的证据只值 0.95 的基准分，卡在 0.90 留出形态缺项的余量。 */
    public static final double DEFAULT_EXACT = 0.90;
    /** 别名路径默认阈值。人工维护的别名词条本身就是院内认过的叫法，卡在基准分 0.80 上。 */
    public static final double DEFAULT_ALIAS = 0.80;
    /** 模式路径默认阈值。卡在「只有一个弱加分」（0.40+0.10=0.50）之下，须两项证据齐备才放行。 */
    public static final double DEFAULT_PATTERN = 0.55;
    /** 模型路径默认阈值。模型语义排序没有字面证据可比，宁可多要人看一眼（经验推断）。 */
    public static final double DEFAULT_MODEL = 0.75;

    private final Map<MatchPath, Double> thresholds;

    private PathThresholdPolicy(Map<MatchPath, Double> thresholds) {
        this.thresholds = Collections.unmodifiableMap(new EnumMap<>(thresholds));
    }

    /** 全默认档：精确 0.90 / 别名 0.80 / 模式 0.55 / 模型 0.75。 */
    public static PathThresholdPolicy defaults() {
        Map<MatchPath, Double> m = new EnumMap<>(MatchPath.class);
        m.put(MatchPath.EXACT, DEFAULT_EXACT);
        m.put(MatchPath.CONCEPT_MAP, DEFAULT_EXACT);
        m.put(MatchPath.ALIAS, DEFAULT_ALIAS);
        m.put(MatchPath.PATTERN, DEFAULT_PATTERN);
        m.put(MatchPath.MODEL, DEFAULT_MODEL);
        return new PathThresholdPolicy(m);
    }

    /** 从键值对构造（供配置加载与测试使用）。未给出的路径回落到默认档。 */
    public static PathThresholdPolicy of(Map<MatchPath, Double> custom) {
        Map<MatchPath, Double> m = new EnumMap<>(MatchPath.class);
        for (Map.Entry<MatchPath, Double> e : defaults().thresholds.entrySet()) {
            m.put(e.getKey(), e.getValue());
        }
        if (custom != null) {
            custom.forEach((path, v) -> {
                if (path != null) {
                    m.put(path, requireRange(path, v));
                }
            });
        }
        return new PathThresholdPolicy(m);
    }

    private static double requireRange(MatchPath path, Double v) {
        double d = v == null ? Double.NaN : v;
        if (Double.isNaN(d) || d < 0.0 || d > 1.0) {
            throw new DictionaryException(DictionaryErrorCode.THRESHOLD_OUT_OF_RANGE,
                    "路径 '%s' 的置信度阈值取值非法：%s，须在 [0,1] 内", path.zh(), String.valueOf(v));
        }
        return d;
    }

    /** 该路径当前生效的阈值。 */
    public double thresholdFor(MatchPath path) {
        if (path == null) {
            throw new DictionaryException(DictionaryErrorCode.THRESHOLD_OUT_OF_RANGE,
                    "匹配路径为空，无法取阈值；不接受以「未知路径」默认放行");
        }
        Double v = thresholds.get(path);
        if (v == null) {
            throw new DictionaryException(DictionaryErrorCode.THRESHOLD_OUT_OF_RANGE,
                    "路径 '%s' 未配置置信度阈值，拒绝按默认值兜底放行", path.zh());
        }
        return v;
    }

    /** 返回调过一条路径的新策略实例；本实例不变。 */
    public PathThresholdPolicy withThreshold(MatchPath path, double newThreshold) {
        requireRange(path, newThreshold);
        Map<MatchPath, Double> m = new LinkedHashMap<>(thresholds);
        m.put(path, newThreshold);
        Map<MatchPath, Double> keyed = new EnumMap<>(MatchPath.class);
        keyed.putAll(m);
        return new PathThresholdPolicy(keyed);
    }

    /** 路径 → 阈值，供阈值调整对照时逐条列出。 */
    public Map<MatchPath, Double> asMap() {
        return thresholds;
    }

    /** 「模式:0.55 / 精确:0.90 / …」，用于审计摘要与界面一行速览。 */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        thresholds.forEach((p, t) -> {
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(p.zh()).append(':').append(String.format("%.2f", t));
        });
        return sb.toString();
    }

    /** 只含四条主路径（精确/别名/模式/模型）的对照视图，已发布映射随精确一档。 */
    public Map<String, Double> fourPathView() {
        Map<String, Double> out = new LinkedHashMap<>();
        out.put(MatchPath.EXACT.zh(), thresholdFor(MatchPath.EXACT));
        out.put(MatchPath.ALIAS.zh(), thresholdFor(MatchPath.ALIAS));
        out.put(MatchPath.PATTERN.zh(), thresholdFor(MatchPath.PATTERN));
        out.put(MatchPath.MODEL.zh(), thresholdFor(MatchPath.MODEL));
        return out;
    }
}