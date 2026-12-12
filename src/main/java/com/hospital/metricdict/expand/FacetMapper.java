package com.hospital.metricdict.expand;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * 选项语义映射：把选项树翻译成三类口径筛选面。
 *
 * <p>选项键固定三个，各自独立解析、任意组合：
 * <ul>
 *   <li>{@code level} —— 口径层级，候选口径须落在该层级节点的子树内；</li>
 *   <li>{@code window} —— 生效时间窗，格式 {@code 起日/止日}、{@code 起日}（不限止）
 *       或 {@code /止日}（不限起）；</li>
 *   <li>{@code exclude} —— 排除条件，口径原文或名称命中任一排除词即剔除。</li>
 * </ul>
 *
 * <p>其余选项键（如 {@code limit}、{@code active_only}）原样保留在选项树里，
 * 供规则引擎与后续派生使用，但不参与本步筛选——不认识就当噪声丢掉，
 * 才是口径静默漏筛的主要来源。
 */
public final class FacetMapper {

    public static final String OPTION_LEVEL = "level";
    public static final String OPTION_WINDOW = "window";
    public static final String OPTION_EXCLUDE = "exclude";

    private FacetMapper() {
    }

    /** 从已解析的选项树取语义；三个筛选面一个都没给时报错，不返回「全量候选」。 */
    public static CaliberFacets from(OptionNode node) {
        String level = node.stringOption(OPTION_LEVEL)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .orElse(null);
        LocalDate[] window = parseWindow(node.stringOption(OPTION_WINDOW).orElse("").trim());
        List<String> exclusions = parseExclusions(node.stringOption(OPTION_EXCLUDE).orElse(""));

        if (level == null && window[0] == null && window[1] == null && exclusions.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.EXPRESSION_NO_CRITERION,
                    "展开表达式未给出任何口径筛选条件：至少要给出一条 level / window / exclude，"
                    + "否则会把整本字典当作候选集推给信息科");
        }
        return new CaliberFacets(node.name(), level, window[0], window[1], exclusions);
    }

    /** 解析 {@code window} 取值，返回 {起日, 止日}，两者皆空表示未给时间窗。 */
    static LocalDate[] parseWindow(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LocalDate[]{null, null};
        }
        String[] parts = raw.split("/", -1);
        if (parts.length > 2) {
            throw new DictionaryException(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR,
                    "时间窗 '%s' 格式应为 起日/止日，最多一段斜杠", raw);
        }
        String from = parts[0].trim();
        String to = parts.length > 1 ? parts[1].trim() : "";
        if (parts.length == 1 && from.isEmpty()) {
            return new LocalDate[]{null, null};
        }
        LocalDate windowFrom = parseDate(from, raw, "起日");
        LocalDate windowTo = parseDate(to, raw, "止日");
        if (windowFrom != null && windowTo != null && windowFrom.isAfter(windowTo)) {
            throw new DictionaryException(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR,
                    "时间窗 '%s' 的起日晚于止日，拒绝返回空候选集", raw);
        }
        return new LocalDate[]{windowFrom, windowTo};
    }

    private static LocalDate parseDate(String text, String raw, String which) {
        if (text.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            throw new DictionaryException(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR,
                    "时间窗 '%s' 的%s '%s' 不是 yyyy-MM-dd 日期", raw, which, text, e);
        }
    }

    /** 排除条件按中英文逗号切分，逐项去空格；整段为空返回空列表。 */
    static List<String> parseExclusions(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,，]")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** 便捷入口：一步完成解析 + 语义映射。 */
    public static CaliberFacets parseFacets(String expression) {
        return from(ExpandParser.parse(expression));
    }
}