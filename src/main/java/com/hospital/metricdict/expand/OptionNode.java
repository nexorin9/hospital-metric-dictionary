package com.hospital.metricdict.expand;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 结构化选项树的一层节点。
 *
 * <p>两种形态：
 * <ul>
 *   <li><b>并列</b>：{@code name} 为空串，{@code options} 是顶层选项表，
 *       例如 {@code level: LV-OUTPATIENT, window: 2024-01-01/2024-12-31}；</li>
 *   <li><b>嵌套</b>：{@code name} 为外层标识符（如 {@code descendants}），
 *       {@code options} 是括号内的选项表。</li>
 * </ul>
 * 选项按书写顺序保存在 {@link LinkedHashMap} 中，导出与审计可复现同一顺序。
 */
public record OptionNode(String name, Map<String, OptionValue> options) {

    public OptionNode {
        options = Collections.unmodifiableMap(new LinkedHashMap<>(options));
    }

    public static OptionNode flat(Map<String, OptionValue> options) {
        return new OptionNode("", options);
    }

    public static OptionNode nested(String name, Map<String, OptionValue> options) {
        return new OptionNode(name, options);
    }

    public boolean isNestedForm() {
        return name != null && !name.isEmpty();
    }

    public Optional<OptionValue> option(String key) {
        return Optional.ofNullable(options.get(key));
    }

    public Optional<String> stringOption(String key) {
        return option(key).map(OptionValue::text);
    }

    public Optional<Boolean> booleanOption(String key) {
        return option(key).map(OptionValue::boolValue);
    }

    public Optional<Integer> integerOption(String key) {
        return option(key).map(OptionValue::intValue);
    }

    public List<String> optionNames() {
        return List.copyOf(options.keySet());
    }
}