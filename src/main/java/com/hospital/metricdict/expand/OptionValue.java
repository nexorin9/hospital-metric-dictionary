package com.hospital.metricdict.expand;

/**
 * 表达式中单个选项的取值。
 *
 * <p>取值有四种形态：布尔字面量、整数字面量、字符串（可带引号与反斜杠转义）
 * 以及嵌套选项树。形态在解析时确定，不靠调用方二次猜测。
 *
 * @param type      取值形态
 * @param raw       原始字面量（引号未剥离、转义未还原），用于错误提示与审计
 * @param text      还原后的字符串值；布尔/整数形态下为其字面文本
 * @param boolValue 布尔取值；非布尔形态为 {@code null}
 * @param intValue  整数值；非整数形态为 {@code null}
 * @param nested    嵌套选项树；非嵌套形态为 {@code null}
 */
public record OptionValue(Type type, String raw, String text, Boolean boolValue, Integer intValue, OptionNode nested) {

    public enum Type {
        BOOLEAN, INTEGER, STRING, NESTED
    }

    public static OptionValue ofBoolean(String raw, boolean v) {
        return new OptionValue(Type.BOOLEAN, raw, Boolean.toString(v), v, null, null);
    }

    public static OptionValue ofInteger(String raw, int v) {
        return new OptionValue(Type.INTEGER, raw, Integer.toString(v), null, v, null);
    }

    public static OptionValue ofString(String raw, String text) {
        return new OptionValue(Type.STRING, raw, text, null, null, null);
    }

    public static OptionValue ofNested(OptionNode node) {
        return new OptionValue(Type.NESTED, node.name(), node.name(), null, null, node);
    }

    public boolean isNested() {
        return type == Type.NESTED;
    }
}