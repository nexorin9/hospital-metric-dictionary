package com.hospital.metricdict.expand;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 展开表达式解析与口径语义映射的对照用例。
 *
 * <p>五类输入各有用例，与 {@code github_ref} 参考实现的
 * {@code parseRegular / parseNested / parseQuoted / parseEscapedQuote / parseLiteralBackslash}
 * 一一对照，只是断言语义换成院内口径的层级 / 时间窗 / 排除条件。
 */
class ExpandParserTest {

    @Test
    @DisplayName("常规：并列选项 + 裸字面量，按字面量推断取值形态")
    void parseRegular() {
        OptionNode node = ExpandParser.parse(
                "level: LV-INPATIENT, window: 2025-01-01/2025-12-31, exclude: \"费用类,费用争议类\"");

        assertFalse(node.isNestedForm(), "无括号前缀应解析为并列形式");
        assertEquals(List.of("level", "window", "exclude"), node.optionNames());
        assertEquals(OptionValue.Type.STRING, node.option("level").orElseThrow().type());
        assertEquals(Optional.of("LV-INPATIENT"), node.stringOption("level"));

        CaliberFacets facets = FacetMapper.from(node);
        assertEquals("LV-INPATIENT", facets.level());
        assertEquals(LocalDate.of(2025, 1, 1), facets.windowFrom());
        assertEquals(LocalDate.of(2025, 12, 31), facets.windowTo());
        assertEquals(List.of("费用类", "费用争议类"), facets.exclusions(), "排除词按中英文逗号切分");
    }

    @Test
    @DisplayName("嵌套：括号前缀 + 嵌套取值，保留完整选项树")
    void parseNested() {
        OptionNode node = ExpandParser.parse(
                "expand(level: LV-OUTPATIENT, descendants: depth(limit: 2, strict: true))");

        assertTrue(node.isNestedForm(), "带括号前缀应解析为嵌套形式");
        assertEquals("expand", node.name());
        assertEquals(Optional.of("LV-OUTPATIENT"), node.stringOption("level"));

        OptionValue depth = node.option("descendants").orElseThrow();
        assertTrue(depth.isNested());
        assertEquals("depth", depth.nested().name());
        assertEquals(Optional.of(2), depth.nested().integerOption("limit"));
        assertEquals(Optional.of(Boolean.TRUE), depth.nested().booleanOption("strict"));

        CaliberFacets facets = FacetMapper.from(node);
        assertEquals("expand", facets.scope());
        assertEquals("LV-OUTPATIENT", facets.level());
        assertFalse(facets.hasWindow(), "未给时间窗时不应凭空补出时间窗");
    }

    @Test
    @DisplayName("带引号：双引号取值剥掉引号，原始字面量仍留作审计")
    void parseQuoted() {
        OptionNode node = ExpandParser.parse("level: \"LV-INPATIENT\"");

        OptionValue level = node.option("level").orElseThrow();
        assertEquals(OptionValue.Type.STRING, level.type());
        assertEquals("LV-INPATIENT", level.text());
        assertEquals("\"LV-INPATIENT\"", level.raw());
    }

    @Test
    @DisplayName("转义引号：\\\" 还原为双引号，\\\\ 还原为单个反斜杠")
    void parseEscapedQuote() {
        assertEquals(Optional.of("口径\"原文\"含引号"),
                ExpandParser.parse("note: \"口径\\\"原文\\\"含引号\"").stringOption("note"));
        assertEquals(Optional.of("a\\b"),
                ExpandParser.parse("note: \"a\\\\b\"").stringOption("note"));
    }

    @Test
    @DisplayName("字面反斜杠：未定义转义原样保留，\\7 不被当成转义吃掉")
    void parseLiteralBackslash() {
        assertEquals(Optional.of("C:\\temp\\7"),
                ExpandParser.parse("path: \"C:\\temp\\7\"").stringOption("path"));
    }

    @Test
    @DisplayName("拒绝：裸标识符后既无取值也无括号，不按空选项放行")
    void rejectsBareIdentifier() {
        DictionaryException e = assertThrows(DictionaryException.class, () -> ExpandParser.parse("level"));
        assertEquals(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR, e.errorCode());
        assertTrue(e.getMessage().contains("level"), "报错信息应指出出问题的标识符，实际：" + e.getMessage());
    }

    @Test
    @DisplayName("拒绝：同一表达式内重复选项名，不做后者覆盖")
    void rejectsDuplicateOption() {
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> ExpandParser.parse("level: LV-INPATIENT, level: LV-OUTPATIENT"));
        assertEquals(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR, e.errorCode());
        assertTrue(e.getMessage().contains("重复"), "实际：" + e.getMessage());
    }

    @Test
    @DisplayName("拒绝：未闭合括号与未闭合引号都报语法错，不做半棵树的降级")
    void rejectsUnclosedConstructs() {
        assertEquals(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR, assertThrows(DictionaryException.class,
                () -> ExpandParser.parse("expand(level: LV-OUTPATIENT")).errorCode());
        assertEquals(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR, assertThrows(DictionaryException.class,
                () -> ExpandParser.parse("level: \"LV-INPATIENT")).errorCode());
    }

    @Test
    @DisplayName("拒绝：表达式不含任何口径筛选条件时显式失败，不把整本字典当候选集")
    void rejectsExpressionWithoutCriterion() {
        OptionNode node = ExpandParser.parse("limit: 20");
        DictionaryException e = assertThrows(DictionaryException.class, () -> FacetMapper.from(node));
        assertEquals(DictionaryErrorCode.EXPRESSION_NO_CRITERION, e.errorCode());
    }

    @Test
    @DisplayName("时间窗：起日晚于止日、斜杠超过一段，均显式报错")
    void rejectsBadWindow() {
        assertEquals(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR, assertThrows(DictionaryException.class,
                () -> FacetMapper.parseFacets("level: LV-INPATIENT, window: 2025-06-01/2025-01-01")).errorCode());
        assertEquals(DictionaryErrorCode.EXPRESSION_SYNTAX_ERROR, assertThrows(DictionaryException.class,
                () -> FacetMapper.parseFacets("level: LV-INPATIENT, window: 2025-01-01/2025-06-01/2025-12-31")).errorCode());
    }

    @Test
    @DisplayName("时间窗与口径生效期按半开区间判交集：重叠为真，两端错开为假")
    void windowOverlap() {
        CaliberFacets year = FacetMapper.parseFacets("level: LV-INPATIENT, window: 2025-01-01/2025-12-31");
        assertTrue(year.overlapsWindow(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 6, 30)));
        assertFalse(year.overlapsWindow(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31)));
        assertTrue(year.overlapsWindow(LocalDate.of(2025, 7, 1), null), "无止日视为长期有效");

        CaliberFacets h1 = FacetMapper.parseFacets("level: LV-INPATIENT, window: 2025-01-01/2025-06-30");
        assertFalse(h1.overlapsWindow(LocalDate.of(2025, 7, 1), null), "口径生效期整体晚于窗口");

        CaliberFacets noWindow = FacetMapper.parseFacets("level: LV-INPATIENT");
        assertFalse(noWindow.hasWindow());
        assertTrue(noWindow.overlapsWindow(LocalDate.of(1999, 1, 1), LocalDate.of(1999, 12, 31)),
                "未给时间窗时不做期间过滤");
    }

    @Test
    @DisplayName("三类筛选面可任意组合，各自独立解析")
    void facetCombination() {
        CaliberFacets f = FacetMapper.parseFacets(
                "level: \"LV-OUTPATIENT\", window: 2025-07-01, exclude: \"门诊处方数\"");

        assertTrue(f.hasLevel());
        assertEquals("LV-OUTPATIENT", f.level());
        assertEquals(LocalDate.of(2025, 7, 1), f.windowFrom());
        assertEquals(null, f.windowTo(), "只给起日时止日应为空，表示不限");
        assertTrue(f.hasExclusions());
        assertEquals(List.of("门诊处方数"), f.exclusions());
    }
}