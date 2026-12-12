package com.hospital.metricdict.expand;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 取数诉求句 → 结构化口径展开表达式。
 *
 * <p><b>这是源产品没有的一块新建能力</b>：参考实现收到的输入本就是人工拼好的
 * {@code key: value} 表达式串，映射由提问的人自己完成；院内信息科接到的是一句
 * 「上个月住院次均费用统方」，把它变成可核对的口径表达式串是本系统必须自己接上的一步。
 *
 * <p>映射只做三件事，全部确定性、可复算，不猜业务口径：
 * <ol>
 *   <li><b>口径层级</b>：按院内口径层级关键词表定位（如「住院/在院/次均/床位」→ 住院层级）；</li>
 *   <li><b>时间窗</b>：绝对期间（2025年7月、2025-01-01~2025-03-31）或相对期间
 *       （上个月、上季度、去年同期、今年）折算成起止日期，相对词以调用方给的「今天」为基准；</li>
 *   <li><b>排除条件</b>：把「不含 X」「排除 X」里的 X 抽出来原样交给筛选器。</li>
 * </ol>
 *
 * <p>抽不出任何一项时抛 {@code REQUEST_UNMAPPED}——宁可让信息科把话说清楚，
 * 也不把一句没听懂的话硬展开成「全院所有口径」。
 *
 * <p>映射结果里始终带一份 {@code unmappedTerms}：诉求句里被消费掉时间词与关键词之后
 * 剩下的实词，原样交给信息科在界面上确认。这份清单是「机器听懂了哪一部分」的凭据，
 * 映射结果本身不直接推进任何口径状态。
 */
public final class RequestExpressionMapper {

    /** 口径层级关键词表：院内口径层级编码 ← 诉求句里的说法。 */
    private static final Map<String, String> LEVEL_KEYWORDS = new LinkedHashMap<>();

    static {
        // 住院侧
        for (String k : List.of("住院", "在院", "出院", "入院", "次均", "床位", "出院者")) {
            LEVEL_KEYWORDS.put(k, "LV-INPATIENT");
        }
        // 门诊侧
        for (String k : List.of("门诊", "处方", "诊断", "挂号", "急诊")) {
            LEVEL_KEYWORDS.put(k, "LV-OUTPATIENT");
        }
        // 器械耗材侧
        for (String k : List.of("器械", "耗材", "设备", "物资", "采购")) {
            LEVEL_KEYWORDS.put(k, "LV-DEVICE");
        }
    }

    /** 相对期间说法 → 折算方式。顺序即匹配优先级，长词先于短词。 */
    private static final Map<String, String> RELATIVE_PERIODS = new LinkedHashMap<>();

    static {
        RELATIVE_PERIODS.put("去年同期", "去年同期");
        RELATIVE_PERIODS.put("上上个月", "上月上月");
        RELATIVE_PERIODS.put("上个月", "上月");
        RELATIVE_PERIODS.put("上月", "上月");
        RELATIVE_PERIODS.put("本月", "本月");
        RELATIVE_PERIODS.put("当月", "本月");
        RELATIVE_PERIODS.put("这个月", "本月");
        RELATIVE_PERIODS.put("上季度", "上季");
        RELATIVE_PERIODS.put("上个季度", "上季");
        RELATIVE_PERIODS.put("上个月度", "上月");
        RELATIVE_PERIODS.put("本季度", "本季");
        RELATIVE_PERIODS.put("上个季度度", "上季");
        RELATIVE_PERIODS.put("今年", "今年");
        RELATIVE_PERIODS.put("本年度", "今年");
        RELATIVE_PERIODS.put("去年", "去年");
        RELATIVE_PERIODS.put("上年度", "去年");
    }

    /** 绝对期间：2025年7月 / 2025-7 / 2025/07 */
    private static final Pattern ABSOLUTE_MONTH = Pattern.compile("(\\d{4})\\s*[-年/.]\\s*(\\d{1,2})\\s*月?");
    /** 绝对区间：2025-01-01~2025-03-31（分隔符含 ~ ～ 至 到 空格） */
    private static final Pattern ABSOLUTE_RANGE = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2})\\s*[~～至到\\-]\\s*(\\d{4}-\\d{2}-\\d{2})");

    /** 排除说法：不含/排除/剔除/去掉/不含在 + 可选引号 + 捕获词 */
    private static final Pattern EXCLUSION = Pattern.compile(
            "(?:不含|不包含|排除|剔除|去掉|去除)\\s*[「“\"']?([^」”\"'，。；、\\s]{1,20})[」”\"']?");

    /** 诉求句里纯语气/流程词，不参与筛选；用于算「未映射实词」。 */
    private static final Set<String> STOPWORDS = new LinkedHashSet<>(List.of(
            "的", "了", "和", "与", "及", "等", "一下", "给我", "帮我", "请问", "请", "麻烦", "统计",
            "数据", "报表", "情况", "汇总", "合计", "明细", "台账", "口径", "指标", "数量", "个数",
            "多少", "哪些", "什么", "这个", "那个", "我们", "科室", "全院", "一份", "出来", "需要"));

    private RequestExpressionMapper() {
    }

    /**
     * 一条诉求句的映射结果。
     *
     * @param expression     交给展开服务解析的表达式串
     * @param level          抽到的口径层级；可空
     * @param levelCandidates 命中的全部层级关键词（多于一个时以最先出现的那个为准，其余留给人工确认）
     * @param windowFrom     时间窗起日；可空
     * @param windowTo       时间窗止日（含当日）；可空
     * @param timePhrase     命中的期间说法原文（相对词或绝对期间），便于界面回显
     * @param exclusions     排除词
     * @param matchedKeywords 全部被消费的关键词，按出现顺序
     * @param unmappedTerms  未参与筛选的实词，交给人工确认
     * @param basis          层级取值的判据说明（如「按诉求句中最先出现的关键词『住院』」）
     */
    public record Mapping(String expression, String level, List<String> levelCandidates,
                          LocalDate windowFrom, LocalDate windowTo, String timePhrase,
                          List<String> exclusions, List<String> matchedKeywords,
                          List<String> unmappedTerms, String basis) {
        public Mapping {
            levelCandidates = List.copyOf(levelCandidates);
            exclusions = List.copyOf(exclusions);
            matchedKeywords = List.copyOf(matchedKeywords);
            unmappedTerms = List.copyOf(unmappedTerms);
        }

        public boolean hasLevel() {
            return level != null && !level.isBlank();
        }

        public boolean hasWindow() {
            return windowFrom != null || windowTo != null;
        }

        public String windowText() {
            if (!hasWindow()) {
                return null;
            }
            return (windowFrom == null ? "" : windowFrom.toString()) + "/"
                    + (windowTo == null ? "" : windowTo.toString());
        }
    }

    /** 用系统当前日期作为「今天」折算相对期间。 */
    public static Mapping map(String request) {
        return map(request, LocalDate.now());
    }

    /**
     * 诉求句 → 结构化表达式。
     *
     * @param today 相对期间的基准日；测试与离线重放可注入固定值，保证折算可复算
     * @throws DictionaryException 诉求句为空，或抽不出任何 level / window / exclude（REQUEST_UNMAPPED）
     */
    public static Mapping map(String request, LocalDate today) {
        String text = normalize(request);
        if (text.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.REQUEST_UNMAPPED,
                    "取数诉求句为空：请写清楚要统计的业务对象与时间范围，例如「上个月住院次均费用统方」");
        }

        List<String> matched = new ArrayList<>();
        String consumed = text;

        // 1) 绝对区间优先于绝对月份，避免把「2025-01-01~2025-03-31」里的第一个月误读成整个区间
        LocalDate from = null;
        LocalDate to = null;
        String timePhrase = null;
        Matcher range = ABSOLUTE_RANGE.matcher(consumed);
        if (range.find()) {
            from = LocalDate.parse(range.group(1));
            to = LocalDate.parse(range.group(2));
            if (from.isAfter(to)) {
                throw new DictionaryException(DictionaryErrorCode.REQUEST_UNMAPPED,
                        "取数诉求句 '%s' 中的区间起日晚于止日，拒绝折算成空时间窗", request);
            }
            timePhrase = range.group();
            matched.add(range.group());
            consumed = replaceFirst(consumed, range.group(), "");
        }

        if (to == null) {
            Matcher month = ABSOLUTE_MONTH.matcher(consumed);
            if (month.find()) {
                int year = Integer.parseInt(month.group(1));
                int mon = Integer.parseInt(month.group(2));
                if (mon < 1 || mon > 12) {
                    throw new DictionaryException(DictionaryErrorCode.REQUEST_UNMAPPED,
                            "取数诉求句 '%s' 中的月份 '%s' 不是 1–12", request, month.group());
                }
                YearMonth ym = YearMonth.of(year, mon);
                from = ym.atDay(1);
                to = ym.atEndOfMonth();
                timePhrase = month.group();
                matched.add(month.group());
                consumed = replaceFirst(consumed, month.group(), "");
            }
        }

        if (to == null) {
            for (Map.Entry<String, String> e : RELATIVE_PERIODS.entrySet()) {
                if (consumed.contains(e.getKey())) {
                    LocalDate[] w = resolve(e.getValue(), today);
                    from = w[0];
                    to = w[1];
                    timePhrase = e.getKey();
                    matched.add(e.getKey());
                    consumed = replaceFirst(consumed, e.getKey(), "");
                    break;
                }
            }
        }

        // 2) 排除词
        List<String> exclusions = new ArrayList<>();
        Matcher ex = EXCLUSION.matcher(consumed);
        while (ex.find()) {
            String token = ex.group(1).trim();
            if (!token.isEmpty() && !exclusions.contains(token)) {
                exclusions.add(token);
            }
        }
        for (String token : exclusions) {
            consumed = consumed.replace(token, "");
        }

        // 3) 口径层级：按出现位置取最先命中的关键词，全部命中项留给人看
        String level = null;
        String levelWord = null;
        List<String> levelCandidates = new ArrayList<>();
        int levelPos = Integer.MAX_VALUE;
        for (Map.Entry<String, String> e : LEVEL_KEYWORDS.entrySet()) {
            int pos = indexOfWord(consumed, e.getKey());
            if (pos < 0) {
                continue;
            }
            matched.add(e.getKey());
            String code = e.getValue();
            if (!levelCandidates.contains(code)) {
                levelCandidates.add(code);
            }
            if (pos < levelPos) {
                levelPos = pos;
                level = code;
                levelWord = e.getKey();
            }
        }
        if (level != null) {
            consumed = replaceFirst(consumed, levelWord, "");
        }

        if (level == null && to == null && exclusions.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.REQUEST_UNMAPPED,
                    "取数诉求句 '%s' 未抽取出任何可映射的口径关键词（口径层级、时间范围、排除条件都没有）；"
                            + "请补写统计对象与时间，例如「上个月住院次均费用统方」", request);
        }

        List<String> unmapped = unmappedTerms(consumed);
        String basis = level == null
                ? "诉求句未给出口径层级，按不限层级展开"
                : "按诉求句中最先出现的关键词『%s』定位到层级 %s".formatted(levelWord, level);

        String expression = buildExpression(level, from, to, exclusions);
        return new Mapping(expression, level, levelCandidates, from, to, timePhrase,
                exclusions, matched, unmapped, basis);
    }

    /** 相对期间折算；相对词必须由调用方给定的「今天」推出，不读系统时钟，便于离线复算。 */
    static LocalDate[] resolve(String period, LocalDate today) {
        // 允许直接传院内口语（「上个月」「上季度」），先归一到折算分支认得的键再算
        String key = RELATIVE_PERIODS.getOrDefault(period, period);
        YearMonth ym = YearMonth.from(today);
        return switch (key) {
            case "本月" -> new LocalDate[]{ym.atDay(1), ym.atEndOfMonth()};
            case "上月" -> {
                YearMonth p = ym.minusMonths(1);
                yield new LocalDate[]{p.atDay(1), p.atEndOfMonth()};
            }
            case "上月上月" -> {
                YearMonth p = ym.minusMonths(2);
                yield new LocalDate[]{p.atDay(1), p.atEndOfMonth()};
            }
            case "去年同期" -> {
                YearMonth p = ym.minusYears(1);
                yield new LocalDate[]{p.atDay(1), p.atEndOfMonth()};
            }
            case "本季" -> {
                int q = (today.getMonthValue() - 1) / 3;
                int sMonth = q * 3 + 1;
                yield new LocalDate[]{LocalDate.of(today.getYear(), sMonth, 1),
                        LocalDate.of(today.getYear(), sMonth + 2, 1).withDayOfMonth(
                                LocalDate.of(today.getYear(), sMonth + 2, 1).lengthOfMonth())};
            }
            case "上季" -> {
                int q = (today.getMonthValue() - 1) / 3;
                int sMonth = q * 3 + 1;
                int y = today.getYear();
                if (sMonth == 1) {
                    y -= 1;
                    sMonth = 10;
                } else {
                    sMonth -= 3;
                }
                yield new LocalDate[]{LocalDate.of(y, sMonth, 1),
                        LocalDate.of(y, sMonth + 2, 1).withDayOfMonth(
                                LocalDate.of(y, sMonth + 2, 1).lengthOfMonth())};
            }
            case "今年" -> new LocalDate[]{LocalDate.of(today.getYear(), 1, 1),
                    LocalDate.of(today.getYear(), 12, 31)};
            case "去年" -> new LocalDate[]{LocalDate.of(today.getYear() - 1, 1, 1),
                    LocalDate.of(today.getYear() - 1, 12, 31)};
            default -> throw new IllegalArgumentException("未知相对期间：" + period);
        };
    }

    /** 拼出交给 ExpandParser 的表达式串；排除词用双引号包住，避免中文逗号把取值切开。 */
    static String buildExpression(String level, LocalDate from, LocalDate to, List<String> exclusions) {
        List<String> parts = new ArrayList<>();
        if (level != null && !level.isBlank()) {
            parts.add("level: " + level);
        }
        if (from != null || to != null) {
            parts.add("window: " + (from == null ? "" : from) + "/" + (to == null ? "" : to));
        }
        if (!exclusions.isEmpty()) {
            String joined = String.join(",", exclusions).replace("\\", "\\\\").replace("\"", "\\\"");
            parts.add("exclude: \"" + joined + "\"");
        }
        return String.join(", ", parts);
    }

    private static List<String> unmappedTerms(String remaining) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : remaining.split("[\\s，,。.；;、：:？?！!（）()「」“”\"']+")) {
            String t = raw.trim();
            if (t.length() < 2 || STOPWORDS.contains(t)) {
                continue;
            }
            out.add(t);
        }
        List<String> list = new ArrayList<>(out);
        return list.size() > 12 ? list.subList(0, 12) : list;
    }

    private static String normalize(String request) {
        return request == null ? "" : request.replaceAll("\\s+", " ").trim();
    }

    private static int indexOfWord(String text, String word) {
        return text.indexOf(word);
    }

    /** 只替换第一次出现，避免把诉求句里的同名词整段抹掉后误判未映射词。 */
    private static String replaceFirst(String text, String target, String replacement) {
        int pos = text.indexOf(target);
        if (pos < 0) {
            return text;
        }
        return text.substring(0, pos) + replacement + text.substring(pos + target.length());
    }
}