package com.hospital.metricdict.mapping;

import java.util.List;
import java.util.Locale;

/**
 * 从「列名 / 口径名 + 口径说明 + 样例值」里抽一份可比较的形态签名：
 * 字符类型（值域）、单位、时间窗。确定性挂载的第 3 步（模式匹配）全靠它。
 *
 * <p>抽取规则是写死的、可复算的，不含任何模型推断：
 * <ol>
 *   <li><b>单位</b>：在分词形态里按词元匹配单位表（{@link #UNIT_LEXICON}），
 *       长的先匹配（{@code mmol/l} 必须先于 {@code l}）。
 *       口径侧允许从口径说明里取<b>首个</b>提到的单位——一条口径说明通常只讲一个计量口径，
 *       取首个比「取全部」更接近该口径的主单位。</li>
 *   <li><b>时间窗</b>：按显式时间词判定，年 &gt; 季 &gt; 月 &gt; 日，
 *       「日期」「时间」默认按日粒度；没有时间词即 {@link TimeWindow#NONE}。</li>
 *   <li><b>字符类型</b>：单位优先（{@code %}→比率、{@code 元}→金额、计量单位→度量），
 *       其次时间窗（日期），再次样例值形态（全数值→数值、编码样式→编码），最后为文本。</li>
 * </ol>
 */
public final class SignatureExtractor {

    private SignatureExtractor() {
    }

    /** 单位表，按长度降序匹配；顺序即优先级，不得随意调整。 */
    public static final List<String> UNIT_LEXICON = List.of(
            "mmol/l", "μmol/l", "ug/ml", "ng/ml", "g/l", "mg/dl", "mmol", "μmol",
            "kg", "mg", "ug", "g", "ml", "l", "%", "元", "次", "人", "天", "小时");

    /** 值域字符类型。 */
    public enum ValueKind {
        RATE("比率"),
        AMOUNT("金额"),
        MEASURE("度量值"),
        DATE("日期时间"),
        NUMERIC("数值"),
        CODE("编码"),
        TEXT("文本");

        private final String zh;

        ValueKind(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    /** 时间窗粒度。 */
    public enum TimeWindow {
        NONE("无时间窗"),
        DAY("日"),
        MONTH("月"),
        QUARTER("季"),
        YEAR("年");

        private final String zh;

        TimeWindow(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    /**
     * 形态签名。{@code unit} 为空串表示未识别到单位（不用 null，避免调用方到处判空）。
     */
    public record Signature(ValueKind kind, String unit, TimeWindow window, String key) {

        public boolean hasUnit() {
            return !unit.isEmpty();
        }

        public boolean hasWindow() {
            return window != TimeWindow.NONE;
        }
    }

    /** 报表列侧抽取：列名 + 样例值。 */
    public static Signature ofColumn(ExportColumn column) {
        return of(column.colName(), "", column.sampleValues());
    }

    /** 口径侧抽取：口径名 + 口径说明（无样例）。 */
    public static Signature ofCaliber(CaliberView caliber) {
        return of(caliber.caliberName(), caliber.caliberText(), List.of());
    }

    /**
     * 通用抽取。
     *
     * @param primaryName 主名称（列名 / 口径名）
     * @param description 口径说明（列侧传空串）
     * @param samples     样例值（口径侧传空表）
     */
    public static Signature of(String primaryName, String description, List<String> samples) {
        String display = ColumnNameNormalizer.display(primaryName);
        String key = ColumnNameNormalizer.key(primaryName);

        String unit = findUnit(display);
        if (unit.isEmpty() && description != null && !description.isBlank()) {
            unit = findUnit(ColumnNameNormalizer.display(description));
        }
        TimeWindow window = findWindow(display);
        ValueKind kind = kindOf(unit, window, samples, display);
        return new Signature(kind, unit, window, key);
    }

    /** 词元级单位匹配：长单位优先。 */
    private static String findUnit(String display) {
        for (String u : UNIT_LEXICON) {
            if (containsToken(display, u)) {
                return u;
            }
        }
        return "";
    }

    /** 单位只认「词元命中」或「紧贴中文的连写」，避免把 {@code total} 里的 {@code l} 当成单位。 */
    private static boolean containsToken(String display, String unit) {
        if (unit.equals("%")) {
            // 百分号常与中文连写（占比%、治愈率%），不按词元切分，直接看字符
            return display.contains("%");
        }
        for (String t : ColumnNameNormalizer.tokens(display)) {
            if (t.equals(unit)) {
                return true;
            }
        }
        return false;
    }

    private static TimeWindow findWindow(String display) {
        if (display.contains("年月") || display.contains("月份")) {
            return TimeWindow.MONTH;
        }
        if (display.contains("年度")) {
            return TimeWindow.YEAR;
        }
        if (display.contains("季度")) {
            return TimeWindow.QUARTER;
        }
        if (display.contains("日期") || display.contains("时间")) {
            return TimeWindow.DAY;
        }
        for (String t : ColumnNameNormalizer.tokens(display)) {
            if (t.equals("年")) {
                return TimeWindow.YEAR;
            }
            if (t.equals("月")) {
                return TimeWindow.MONTH;
            }
            if (t.equals("日")) {
                return TimeWindow.DAY;
            }
        }
        return TimeWindow.NONE;
    }

    private static ValueKind kindOf(String unit, TimeWindow window, List<String> samples, String display) {
        if (unit.equals("%")) {
            return ValueKind.RATE;
        }
        if (unit.equals("元")) {
            return ValueKind.AMOUNT;
        }
        if (UNIT_LEXICON.contains(unit) && !unit.equals("次") && !unit.equals("人")
                && !unit.equals("天") && !unit.equals("小时")) {
            return ValueKind.MEASURE;
        }
        if (window != TimeWindow.NONE) {
            return ValueKind.DATE;
        }
        if (!samples.isEmpty() && allNumeric(samples)) {
            return ValueKind.NUMERIC;
        }
        if (display.contains("编码") || display.contains("代码") || display.contains("id")) {
            return ValueKind.CODE;
        }
        if (display.contains("次") || display.contains("人") || display.contains("天")
                || display.contains("小时")) {
            return ValueKind.NUMERIC;
        }
        return ValueKind.TEXT;
    }

    /** 全数值样例（允许千分位、百分号、货币符号与负号）。 */
    private static boolean allNumeric(List<String> samples) {
        for (String s : samples) {
            String v = SampleNormalizer.normalizeOne(s).replace(",", "")
                    .replace("%", "").replace("￥", "").replace("¥", "");
            if (v.isEmpty()) {
                return false;
            }
            if (!v.matches("[-+]?\\d+(\\.\\d+)?")) {
                return false;
            }
        }
        return true;
    }

    /** 口径的最小只读视图：让抽取逻辑不必依赖整个 {@code Caliber}。 */
    public record CaliberView(String caliberCode, String caliberName, String caliberText) {
    }

    /** 由视图构造，兼容大小写无关的比较。 */
    public static CaliberView view(String code, String name, String text) {
        return new CaliberView(code == null ? "" : code.toLowerCase(Locale.ROOT),
                name == null ? "" : name, text == null ? "" : text);
    }
}
