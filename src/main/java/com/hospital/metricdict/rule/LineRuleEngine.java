package com.hospital.metricdict.rule;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 行式校验规则引擎（扩展名 {@code linecheck}）。
 *
 * <p>规则按行写，一行一条断言，空行与 {@code #} 注释行忽略：
 * <pre>
 *   REQUIRE caliber_code   NOT_BLANK
 *   REQUIRE caliber_text   NOT_CONTAINS "占位"
 *   REJECT   status        EQUALS RETIRED
 * </pre>
 *
 * <p>选行式语法而不是引入脚本语言，是为了让规则文件能被信息科直接改、
 * 出错时报得出行号，且不依赖额外运行时。
 */
public final class LineRuleEngine implements RuleScriptEngine {

    public static final String EXTENSION = "linecheck";

    @Override
    public String extension() {
        return EXTENSION;
    }

    @Override
    public CompiledRule compile(RuleSource source) {
        String fingerprint = RuleFingerprint.sha1(source.source());
        List<RuleStatement> statements = new ArrayList<>();
        String[] lines = source.source().split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i].trim();
            int lineNo = i + 1;
            if (raw.isEmpty() || raw.startsWith("#")) {
                continue;
            }
            List<String> tokens = tokenize(raw, source.name(), lineNo);
            RuleStatement.Kind kind;
            try {
                kind = RuleStatement.Kind.valueOf(tokens.get(0).toUpperCase());
            } catch (IllegalArgumentException e) {
                throw syntax(source.name(), lineNo, "规则动作只能是 REQUIRE、REJECT 或 DERIVE，实际为 '%s'", tokens.get(0));
            }
            if (tokens.size() < 3) {
                throw syntax(source.name(), lineNo, "规则条目过短，应为「动作 字段 算子 [比较值]」：'%s'", raw);
            }
            String field = tokens.get(1);
            RuleStatement.Op op;
            try {
                op = RuleStatement.Op.valueOf(tokens.get(2).toUpperCase());
            } catch (IllegalArgumentException e) {
                throw syntax(source.name(), lineNo, "未知算子 '%s'，可用算子：NOT_BLANK / NOT_CONTAINS / EQUALS / DEPENDS_ON", tokens.get(2));
            }
            int expected = op == RuleStatement.Op.NOT_BLANK ? 3 : 4;
            if (tokens.size() != expected) {
                throw syntax(source.name(), lineNo, "算子 %s 需要 %d 个字段（含动作与字段名），实际给出 %d 个：'%s'",
                        op, expected, tokens.size(), raw);
            }
            String value = op == RuleStatement.Op.NOT_BLANK ? "" : tokens.get(3);
            if (kind == RuleStatement.Kind.DERIVE && op != RuleStatement.Op.DEPENDS_ON) {
                throw syntax(source.name(), lineNo,
                        "派生声明只能配 DEPENDS_ON 算子（写法：DERIVE 上游口径 DEPENDS_ON 下游口径），实际为 '%s'", tokens.get(2));
            }
            if (kind != RuleStatement.Kind.DERIVE && op == RuleStatement.Op.DEPENDS_ON) {
                throw syntax(source.name(), lineNo,
                        "算子 DEPENDS_ON 只能配 DERIVE 动作，不能配 %s", kind);
            }
            statements.add(new RuleStatement(kind, field, op, value, lineNo));
        }
        if (statements.isEmpty()) {
            throw syntax(source.name(), 0, "规则文件 '%s' 里没有任何有效规则条目", source.name());
        }
        return new CompiledRule(EXTENSION, source.name(), fingerprint, statements);
    }

    @Override
    public RuleEvaluation evaluate(CompiledRule compiled, Map<String, Object> facts) {
        List<String> violations = new ArrayList<>();
        for (RuleStatement st : compiled.statements()) {
            if (st.isDerivation()) {
                // 派生声明不参与校验判断：它产出的是依赖边，由 RulePipeline 收集
                continue;
            }
            String actual = text(facts.get(st.field()));
            // 「是否满足」按算子本身求值：NOT_BLANK 即非空、NOT_CONTAINS 即不含
            boolean satisfied = switch (st.op()) {
                case NOT_BLANK -> !actual.isBlank();
                case NOT_CONTAINS -> !actual.contains(st.value());
                case EQUALS -> actual.equals(st.value());
                // 已在上面 continue 掉；留在这里只为让枚举穷尽检查替我们兜住新增算子
                case DEPENDS_ON -> throw new IllegalStateException("派生声明不应进入求值：" + st.describe());
            };
            // REQUIRE：不满足即违规；REJECT：满足即违规
            boolean violation = st.kind() == RuleStatement.Kind.REQUIRE ? !satisfied : satisfied;
            if (violation) {
                violations.add(st.describe() + "，实际取值为 '" + actual + "'");
            }
        }
        return new RuleEvaluation(violations, !violations.isEmpty());
    }

    /** 事实取值统一按字符串判定：日期、枚举值在字典里都以文本形态核对。 */
    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 空格切分，双引号包裹的整段保留为一个 token（含转义引号还原）。 */
    static List<String> tokenize(String raw, String sourceName, int lineNo) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length() && raw.charAt(i + 1) == '"') {
                cur.append('"');
                i++;
                continue;
            }
            if (c == '"') {
                inQuote = !inQuote;
                continue;
            }
            if (Character.isWhitespace(c) && !inQuote) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                continue;
            }
            cur.append(c);
        }
        if (inQuote) {
            throw new DictionaryException(DictionaryErrorCode.RULE_SYNTAX_ERROR,
                    "规则文件 '%s' 第 %d 行双引号未闭合：%s", sourceName, lineNo, raw);
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    private static DictionaryException syntax(String sourceName, int lineNo, String template, Object... args) {
        Object[] all = new Object[args.length + 2];
        all[0] = sourceName;
        all[1] = lineNo;
        System.arraycopy(args, 0, all, 2, args.length);
        return new DictionaryException(DictionaryErrorCode.RULE_SYNTAX_ERROR,
                "规则文件 '%s' 第 %d 行：" + template, all);
    }
}