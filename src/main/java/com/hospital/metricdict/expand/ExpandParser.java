package com.hospital.metricdict.expand;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 口径展开表达式解析器。
 *
 * <p>把一条结构化表达式解析成嵌套选项树，供展开服务按口径层级 / 时间窗 / 排除条件
 * 取候选口径。解析语义（并列、嵌套括号、双引号包裹、反斜杠转义、裸标识符拒绝）
 * 与 {@code github_ref} 中的 {@code ExpandParser} 对照实现保持一致，
 * 只是把源项目的概念参数换成院内口径语义。
 *
 * <p>语法：
 * <pre>
 *   expression := 标识符 '(' 选项表 ')'      -- 嵌套形态
 *               | 选项表                      -- 并列形态
 *   选项表     := ( 选项 )+
 *   选项       := 标识符 ':' 取值
 *   取值       := 双引号字符串 | 裸字面量 | 标识符 '(' 选项表 ')'
 * </pre>
 *
 * <p>引号内的转义：{@code \"} 还原为双引号，{@code \\} 还原为单个反斜杠，
 * 其余字符前保留反斜杠原样（{@code \7} 仍是字面反斜杠加 7）。
 *
 * <p>解析失败一律抛 {@link DictionaryException}（{@code EXPRESSION_SYNTAX_ERROR}），
 * 不做「尽力而为」的静默降级——半棵选项树会让口径静默错配，比直接报错更难发现。
 */
public final class ExpandParser {

    private ExpandParser() {
    }

    /** 解析一条展开表达式，失败即显式报错。 */
    public static OptionNode parse(String expression) {
        Cursor c = new Cursor(expression);
        c.skipSpaces();
        String head = c.readIdentifier();
        if (head.isEmpty()) {
            throw syntax("展开表达式为空，或起始处不是合法标识符：%s", excerpt(expression));
        }
        c.skipSpaces();
        if (c.peek() == '(') {
            c.next();
            OptionNode node = OptionNode.nested(head, c.readOptions(true));
            c.skipSpaces();
            if (!c.eof()) {
                throw syntax("嵌套表达式 '%s(...)' 的闭合括号之后存在多余内容：%s", head, c.remainder());
            }
            return node;
        }
        if (c.peek() == ':') {
            c.next();
            Map<String, OptionValue> options = new LinkedHashMap<>();
            putChecked(options, head, c.readValue());
            for (Map.Entry<String, OptionValue> e : c.readOptions(false).entrySet()) {
                putChecked(options, e.getKey(), e.getValue());
            }
            return OptionNode.flat(options);
        }
        throw syntax("标识符 '%s' 后既没有选项值也没有括号参数，拒绝按空选项处理；"
                + "口径筛选表达式须写成 '%s: 取值' 或 '%s(选项: 取值)'", head, head, head);
    }

    /** 重复选项名直接报错，不做「后者覆盖前者」的静默取舍。 */
    private static void putChecked(Map<String, OptionValue> options, String key, OptionValue value) {
        if (options.containsKey(key)) {
            throw syntax("选项 '%s' 在同一条表达式中重复出现，拒绝以后者覆盖前者", key);
        }
        options.put(key, value);
    }

    private static DictionaryException syntax(String template, Object... args) {
        return new DictionaryException(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR, template, args);
    }

    private static String excerpt(String expression) {
        if (expression == null) {
            return "<null>";
        }
        String flat = expression.replaceAll("\\s+", " ").trim();
        return flat.length() <= 60 ? "'" + flat + "'" : "'" + flat.substring(0, 60) + "…'";
    }

    /** 逐字符游标。全部解析逻辑集中在这里，便于逐类对照用例断言。 */
    private static final class Cursor {

        private final String src;
        private int pos;

        Cursor(String src) {
            this.src = src == null ? "" : src;
        }

        boolean eof() {
            return pos >= src.length();
        }

        char peek() {
            return eof() ? '\0' : src.charAt(pos);
        }

        void next() {
            pos++;
        }

        void skipSpaces() {
            while (!eof() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }

        String remainder() {
            return eof() ? "" : src.substring(pos).trim();
        }

        String readIdentifier() {
            int start = pos;
            if (eof() || !isIdentStart(src.charAt(pos))) {
                return "";
            }
            pos++;
            while (!eof() && isIdentPart(src.charAt(pos))) {
                pos++;
            }
            return src.substring(start, pos);
        }

        /** 读一张选项表；{@code insideBrackets=true} 时由右括号收尾并消费掉它。 */
        Map<String, OptionValue> readOptions(boolean insideBrackets) {
            Map<String, OptionValue> out = new LinkedHashMap<>();
            while (true) {
                skipSpaces();
                if (eof()) {
                    if (insideBrackets) {
                        throw syntax("嵌套表达式的括号未闭合，解析在 '%s' 处中断", excerpt(src));
                    }
                    return out;
                }
                if (peek() == ')') {
                    if (!insideBrackets) {
                        throw syntax("并列表达式中出现多余的右括号：%s", remainder());
                    }
                    next();
                    return out;
                }
                if (peek() == ',') {
                    next();
                    skipSpaces();
                    if (eof() || peek() == ')' || peek() == ',') {
                        throw syntax("选项表以逗号结尾，缺少键值对");
                    }
                    continue;
                }
                String key = readIdentifier();
                if (key.isEmpty()) {
                    throw syntax("选项名应为标识符，遇 '%s' 无法继续解析", excerpt(src.substring(pos)));
                }
                skipSpaces();
                if (peek() != ':') {
                    throw syntax("选项 '%s' 后缺少冒号，拒绝按位置猜测取值", key);
                }
                next();
                putChecked(out, key, readValue());
            }
        }

        OptionValue readValue() {
            skipSpaces();
            if (peek() == '"') {
                Quoted quoted = scanQuoted();
                return OptionValue.ofString(quoted.raw(), quoted.text());
            }
            int save = pos;
            String ident = readIdentifier();
            if (!ident.isEmpty() && peek() == '(') {
                next();
                // readOptions(true) 读到右括号即自行消费并返回，这里不再重复消费
                return OptionValue.ofNested(OptionNode.nested(ident, readOptions(true)));
            }
            pos = save;
            String token = readBareToken();
            if (token.isEmpty()) {
                throw syntax("选项取值缺失（冒号后为空），拒绝按空值继续");
            }
            return typed(token);
        }

        /** 扫描一段双引号取值，同时保留原始字面量供审计与错误提示使用。 */
        private Quoted scanQuoted() {
            int openQuote = pos;
            next();
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (eof()) {
                    throw syntax("双引号取值未闭合，解析在 '%s' 处中断", excerpt(src));
                }
                char c = src.charAt(pos);
                if (c == '"') {
                    String raw = src.substring(openQuote, pos + 1);
                    next();
                    return new Quoted(raw, sb.toString());
                }
                if (c == '\\') {
                    pos++;
                    if (eof()) {
                        throw syntax("引号内出现悬空反斜杠，字符串未闭合");
                    }
                    char escaped = src.charAt(pos);
                    pos++;
                    if (escaped == '"' || escaped == '\\') {
                        sb.append(escaped);
                    } else {
                        // 未定义转义保留原样：\7 仍是字面反斜杠加 7
                        sb.append('\\').append(escaped);
                    }
                    continue;
                }
                sb.append(c);
                pos++;
            }
        }

        private String readBareToken() {
            int start = pos;
            while (!eof() && peek() != ',' && peek() != ')') {
                pos++;
            }
            return src.substring(start, pos).trim();
        }

        private OptionValue typed(String token) {
            if ("true".equalsIgnoreCase(token) || "false".equalsIgnoreCase(token)) {
                return OptionValue.ofBoolean(token, Boolean.parseBoolean(token));
            }
            if (token.matches("-?\\d+")) {
                try {
                    return OptionValue.ofInteger(token, Integer.parseInt(token));
                } catch (NumberFormatException overflow) {
                    return OptionValue.ofString(token, token);
                }
            }
            return OptionValue.ofString(token, token);
        }

        private static boolean isIdentStart(char c) {
            return Character.isLetter(c) || c == '_';
        }

        private static boolean isIdentPart(char c) {
            return Character.isLetterOrDigit(c) || c == '_' || c == '-';
        }
    }

    private record Quoted(String raw, String text) {
    }
}