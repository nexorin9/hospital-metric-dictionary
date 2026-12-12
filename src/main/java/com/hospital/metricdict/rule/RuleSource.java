package com.hospital.metricdict.rule;

/**
 * 规则源码：一份待编译的校验/派生规则。
 *
 * @param name   规则来源标识（文件相对路径），进审计表，便于追回「哪一版规则判的」
 * @param source 规则源码全文，指纹按全文计算
 */
public record RuleSource(String name, String source) {

    public RuleSource {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("规则来源标识不能为空");
        }
        source = source == null ? "" : source;
    }
}