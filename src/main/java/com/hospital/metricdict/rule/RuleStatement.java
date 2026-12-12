package com.hospital.metricdict.rule;

/**
 * 一条已解析的规则。
 *
 * @param kind   断言种类：REQUIRE 命中即通过，REJECT 命中即不通过，DERIVE 不做判断只产出依赖边
 * @param field  被检查的事实字段（如 caliber_text）；{@link Kind#DERIVE} 时为上游口径编码
 * @param op     判断算子
 * @param value  比较值；{@link Op#NOT_BLANK} 不用；{@link Kind#DERIVE} 时为下游口径编码
 * @param lineNo 规则文件行号，报错时直接指到行
 */
public record RuleStatement(Kind kind, String field, Op op, String value, int lineNo) {

    public enum Kind {
        /** 命中即通过：不满足即违规。 */
        REQUIRE,
        /** 命中即不通过：满足即违规。 */
        REJECT,
        /** 不做校验判断，只声明一条派生依赖边（本口径依赖 value 指向的口径）。 */
        DERIVE
    }

    public enum Op {
        /** 字段不得为空 */
        NOT_BLANK,
        /** 字段不得包含给定子串 */
        NOT_CONTAINS,
        /** 字段须等于给定值 */
        EQUALS,
        /** 声明依赖：字段（上游口径）依赖 value（下游口径） */
        DEPENDS_ON
    }

    /** 字段取值取不到时按空串处理：缺字段的字典行正是校验规则要拦下的那一类。 */
    public String describe() {
        if (kind == Kind.DERIVE) {
            return "派生依赖 " + field + " 依赖 " + value + "（第 " + lineNo + " 行）";
        }
        String opText = switch (op) {
            case NOT_BLANK -> "不得为空";
            case NOT_CONTAINS -> "不得包含 '" + value + "'";
            case EQUALS -> "须等于 '" + value + "'";
            case DEPENDS_ON -> "依赖 '" + value + "'";
        };
        return (kind == Kind.REQUIRE ? "要求 " : "禁止 ") + field + " " + opText + "（第 " + lineNo + " 行）";
    }

    /** 是否是一条派生依赖声明。 */
    public boolean isDerivation() {
        return kind == Kind.DERIVE;
    }

    /** 派生声明里的上游口径编码；非派生条目返回 {@code null}。 */
    public String upstreamCode() {
        return isDerivation() ? field : null;
    }

    /** 派生声明里的下游口径编码；非派生条目返回 {@code null}。 */
    public String downstreamCode() {
        return isDerivation() ? value : null;
    }
}
