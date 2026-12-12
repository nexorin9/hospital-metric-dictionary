package com.hospital.metricdict.rule;

import java.util.List;

/**
 * 编译后的规则：按源码指纹缓存、同一指纹复用同一份产物。
 *
 * @param extension  引擎扩展名（分发依据）
 * @param sourceName 规则来源标识
 * @param fingerprint 规则源码 SHA-1 指纹
 * @param statements 解析出的规则条目
 */
public record CompiledRule(String extension, String sourceName, String fingerprint, List<RuleStatement> statements) {

    public CompiledRule {
        statements = List.copyOf(statements);
    }
}