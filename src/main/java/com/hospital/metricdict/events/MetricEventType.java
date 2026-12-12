package com.hospital.metricdict.events;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 实时事件通道的四类事件。
 *
 * <p>本产品的交付形态是<b>常驻服务 + 浏览器实时界面</b>：口径待确认、确认结论、写回失败这三件事
 * 都发生在服务进程里，科室统计员不开新页面就不会知道。因此它们被定义成<b>可以推的事件</b>，
 * 而不是只能主动来查的接口。
 *
 * <p>三类事件分别对应业务闭环上的三个卡点：
 * <ul>
 *   <li>{@link #NEW_PENDING_MAPPING}：映射产出<b>待确认</b>草案，需要人来确认。模型产出一律落待确认，
 *       不自动推进状态（{@code NON_HUMAN_TRANSITION_REJECTED}）。</li>
 *   <li>{@link #MAPPING_CONFIRMED}：人工确认后映射成立，口径版本进入可发布态。</li>
 *   <li>{@link #WRITEBACK_FAILED}：写回院内主数据失败（网络、鉴权、字段规范不符），界面必须能看见，
 *       否则界面上看着成功、院内其实没这条口径。</li>
 *   <li>{@link #MAPPING_CONFLICT}：两个统计员同时确认同一条映射，后到者没顶掉先到者，
 *       冲突方必须当场看到「现在是谁的结论」。</li>
 * </ul>
 *
 * <p>事件类型是封闭枚举：界面按这几类渲染，不允许业务侧自造类型混进通道。
 */
public enum MetricEventType {

    /** 新待确认映射：需要人工过目才能往下走。 */
    NEW_PENDING_MAPPING("new-pending-mapping", "新待确认映射", "warn"),

    /** 映射确认结果：人工点确认之后才有。 */
    MAPPING_CONFIRMED("mapping-confirmed", "确认结果", "ok"),

    /** 写回院内主数据失败：必须可见，不能只在日志里。 */
    WRITEBACK_FAILED("writeback-failed", "写回失败", "bad"),

    /**
     * 并发确认冲突：两个统计员同时点了同一条报表列的确认，后到的那一次没顶掉先到者的结果。
     *
     * <p>这条事件单列而不复用 {@link #MAPPING_CONFIRMED}：确认成功是「我方结论成立」，
     * 冲突是「我方结论没生效，且库里现在是别人的结论」。后者必须让后到的人当场看见当前态，
     * 否则界面上一次无反馈的点击就会被人当成「已确认」，等下一轮跑批才发现口径对不上。
     */
    MAPPING_CONFLICT("mapping-conflict", "确认冲突", "bad"),

    /**
     * 运行期错误码上屏：配置缺失、端点不可达、写回失败、模型不可达、规则失败、状态非法等，
     * 一律经 {@code ErrorReporter} 走这条事件推给浏览器。
     *
     * <p>这条事件单列而不复用前面四类：前四类说的是<b>业务走到哪一步</b>，
     * 这一条说的是<b>这一步没走成、卡在哪个错误码上</b>。把「跑挂了」混进「新待确认映射」，
     * 统计员会以为又出了一批草案可以确认，白点一轮；混进「写回失败」更糟——
     * 那会让只看写回面板的人被一次术语服务超时刷屏。
     *
     * <p>payload 固定带 {@code errorCode} / {@code surface} / {@code message} 三个字段，
     * 界面据此渲染错误码徽标与可读消息；消息在推送前已脱敏，不含令牌与内部绝对路径。
     */
    ERROR_SURFACED("error-surfaced", "运行错误", "bad");

    private final String wireName;
    private final String label;
    private final String severity;

    MetricEventType(String wireName, String label, String severity) {
        this.wireName = wireName;
        this.label = label;
        this.severity = severity;
    }

    /**
     * SSE {@code event:} 字段与 JSON {@code type} 字段使用的稳定线名。
     *
     * <p>{@code @JsonValue}：JSON 里出现的是这条线名（{@code "new-pending-mapping"}），
     * 不是 Java 枚举名。对前端和运维日志来说，前者才是线上真正跑的标识，
     * 改内部枚举名不会把已经发出去的事件语义改掉。
     */
    @JsonValue
    public String wireName() {
        return wireName;
    }

    /** 界面显示名（中文，院内口语）。 */
    public String label() {
        return label;
    }

    /** 界面着色档：warn / ok / bad。 */
    public String severity() {
        return severity;
    }

    /** 按线名反查；未知线名返回 {@code null}，由调用方决定是否拒绝。 */
    @JsonCreator
    public static MetricEventType fromWireName(String wireName) {
        if (wireName == null) {
            return null;
        }
        for (MetricEventType t : values()) {
            if (t.wireName.equals(wireName)) {
                return t;
            }
        }
        return null;
    }
}
