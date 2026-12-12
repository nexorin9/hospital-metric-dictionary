package com.hospital.metricdict.expand;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.metrics.Metrics;
import com.hospital.metricdict.metrics.RuntimeMetricKey;
import com.hospital.metricdict.rule.RuleScriptEngineRegistry;
import com.hospital.metricdict.rule.RuleSource;
import com.hospital.metricdict.terms.TerminologyClient;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 口径展开服务：一条取数诉求句 → 一份候选口径集。
 *
 * <p>本类把三段主路径固定成一条可复算的链，供 Web 端点与后续 SSE 复用：
 * <pre>
 *   诉求句
 *     → RequestExpressionMapper.map   诉求句 → 结构化表达式（新建块；源产品输入本就是表达式）
 *     → ExpandParser.parse            选项树（并列 / 嵌套 / 引号 / 转义，与源实现同构）
 *     → FacetMapper.from              口径层级 + 时间窗 + 排除条件
 *     → CaliberSelector.select        逐条筛选并跑发布前校验规则
 *     → ExpandResult                  每条候选都带 caliber_text 与生效期间
 * </pre>
 *
 * <p>候选集<b>只读不写</b>：展开不推进任何口径状态，也不回写院内主数据。确认与发布
 * 由人工在后续环节完成——本系统的职责是把「这台机器到底按哪条口径理解的」摆出来给人看。
 *
 * <p>术语服务（集成面 B）的对接状态随结果一起返回：未配置时给 {@code TERMS_NOT_CONFIGURED}
 * 且同义结果为空，不以本地假接口顶替。
 */
public final class ExpandService {

    /**
     * 一条候选口径的展示视图。
     *
     * @param effectivePeriod 生效期间的可读文字（止日为空时写「现行」），界面上直接显示
     */
    public record CaliberView(String caliberCode, int version, String caliberName, String parentCode,
                              String caliberText, String effectiveFrom, String effectiveTo,
                              String effectivePeriod, String status, List<String> declaredDownstream) {
        public CaliberView {
            declaredDownstream = List.copyOf(declaredDownstream);
        }
    }

    /** 被挡下的口径及逐条原因；界面上单独一块，让信息科看得到「为什么少了一条」。 */
    public record RejectedView(String caliberCode, int version, List<String> reasons) {
        public RejectedView {
            reasons = List.copyOf(reasons);
        }
    }

    /** 一次诉求的完整结果；blocked=true 时 candidates 为空，并带错误码。 */
    public record ExpandResult(String request, String expression, String parsedForm, String formNote,
                               RequestExpressionMapper.Mapping mapping, Map<String, Object> facets,
                               String levelPath, List<CaliberView> candidates, List<RejectedView> rejected,
                               List<String> warnings, String rulesName, String ruleFingerprint,
                               boolean ruleCacheHit, boolean blocked, String errorCode, String errorMessage,
                               TerminologyClient.Check terminology, LocalDate evaluatedOn) {
        public ExpandResult {
            candidates = List.copyOf(candidates);
            rejected = List.copyOf(rejected);
            warnings = List.copyOf(warnings);
        }

        /** 候选条数：JSON 里落成 candidateCount，页面上直接显示「共 N 条」。 */
        public int getCandidateCount() {
            return candidates.size();
        }
    }

    private final CaliberRepository repository;
    private final RuleScriptEngineRegistry registry;
    private final RuleSource rules;
    private final String ruleExtension;
    private final TerminologyClient terminology;
    private final LocalDate today;
    private final Metrics metrics;

    public ExpandService(CaliberRepository repository, RuleScriptEngineRegistry registry,
                         RuleSource rules, String ruleExtension,
                         TerminologyClient terminology, LocalDate today) {
        this(repository, registry, rules, ruleExtension, terminology, today, Metrics.NOOP);
    }

    public ExpandService(CaliberRepository repository, RuleScriptEngineRegistry registry,
                         RuleSource rules, String ruleExtension,
                         TerminologyClient terminology, LocalDate today, Metrics metrics) {
        this.repository = repository;
        this.registry = registry;
        this.rules = rules;
        this.ruleExtension = ruleExtension;
        this.terminology = terminology;
        this.today = today;
        this.metrics = metrics == null ? Metrics.NOOP : metrics;
    }

    public TerminologyClient.Check terminologyCheck() {
        return terminology.check();
    }

    public LocalDate today() {
        return today;
    }

    /** 一句中文取数诉求 → 候选口径集。映射抽不出条件时抛 REQUEST_UNMAPPED。 */
    public ExpandResult expandRequest(String request) {
        RequestExpressionMapper.Mapping mapping = RequestExpressionMapper.map(request, today);
        ExpandResult result = expandExpression(mapping.expression());
        return new ExpandResult(request, result.expression(), result.parsedForm(), result.formNote(),
                mapping, result.facets(), result.levelPath(), result.candidates(), result.rejected(),
                result.warnings(), result.rulesName(), result.ruleFingerprint(), result.ruleCacheHit(),
                result.blocked(), result.errorCode(), result.errorMessage(), result.terminology(),
                result.evaluatedOn());
    }

    /**
     * 结构化表达式 → 候选口径集。
     *
     * <p>语法错、规则跑不起来等阻断情形<b>不吞掉</b>：抛出 {@link DictionaryException}，
     * 由 Web 层统一转成带错误码的响应。调用方拿到空候选集时，一定是「确实没有匹配口径」，
     * 而不是「出错了但没人告诉你」。
     */
    public ExpandResult expandExpression(String expression) {
        long startedAt = System.nanoTime();
        ExpandResult result = doExpandExpression(expression);
        recordExpansion(System.nanoTime() - startedAt);
        return result;
    }

    /**
     * 记一次「跑过展开」。只在这里记，且只在展开成功后记：
     * 统计员在页面上敲一句诉求就出一次展开，这个计数是给人看的「今天跑了多少回」，
     * 失败的展开不计入——把语法错的查询也算成一次成功运行，运行摘要会替人说谎。
     *
     * <p>记指标不能反过来把展开搞坏，故整段包在 try 里：指标出口出问题只丢这一次计数。
     */
    private void recordExpansion(long elapsedNanos) {
        try {
            metrics.withLongMetric(RuntimeMetricKey.EXPAND_DURATION_MS.key(),
                    TimeUnit.NANOSECONDS.toMillis(elapsedNanos));
            metrics.withIntegerMetric(RuntimeMetricKey.EXPAND_COUNT.key(), 1);
        } catch (RuntimeException ex) {
            // 指标是可观测性，不是业务：不因记不上数而让统计员的展开失败。
        }
    }

    private ExpandResult doExpandExpression(String expression) {
        OptionNode parsed = ExpandParser.parse(expression);
        CaliberFacets facets = FacetMapper.from(parsed);
        CaliberSelector.Selection selection =
                new CaliberSelector(repository, registry).select(
                        repository.expansionCandidates(), facets, rules, ruleExtension);

        List<CaliberView> candidates = selection.accepted().stream().map(ExpandService::view).toList();
        List<RejectedView> rejected = new ArrayList<>();
        selection.rejected().forEach((key, reasons) -> rejected.add(
                new RejectedView(codeOf(key), versionOf(key), reasons)));

        return new ExpandResult(null, expression,
                parsed.isNestedForm() ? "嵌套括号形式" : "并列选项形式",
                parsed.isNestedForm() ? "head(选项: 取值, ...)" : "选项: 取值, 选项: 取值",
                null, facetsDoc(facets), levelPathOf(facets.level()),
                candidates, rejected, selection.warnings(),
                rules.name(), selection.fingerprint(), selection.cacheHit(),
                false, "", "", terminology.check(), today);
    }

    /** 取某个编码的某一版口径原文，供界面上「点开看口径原文」。 */
    public CaliberView caliberOf(String caliberCode, int version) {
        Caliber c = repository.findVersion(caliberCode, version)
                .orElseThrow(() -> new DictionaryException(
                        com.hospital.metricdict.error.DictionaryErrorCode.CALIBER_NOT_FOUND,
                        "口径 %s v%d 在院内字典中不存在".formatted(caliberCode, version)));
        return view(c);
    }

    private static CaliberView view(Caliber c) {
        String from = c.effectiveFrom() == null ? "" : c.effectiveFrom().toString();
        String to = c.effectiveTo() == null ? "" : c.effectiveTo().toString();
        return new CaliberView(c.caliberCode(), c.version(), c.caliberName(), c.parentCode(),
                c.caliberText(), from, to,
                from + " ~ " + (to.isEmpty() ? "现行" : to), c.status().name(),
                c.declaredDownstream());
    }

    /**
     * 层级回溯路径（如「住院口径层级 → 出院者床日口径」），界面上显示这条口径挂在哪一层。
     *
     * <p>祖先链不含自己，所以先补上层级锚点本身的名字；层级锚点在院内字典里查不到时
     * 退回显示编码，而不是静默给一条空路径。
     */
    private String levelPathOf(String level) {
        if (level == null || level.isBlank()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        names.add(repository.latestOf(level).map(Caliber::caliberName).orElse(level));
        List<Caliber> chain = repository.ancestors(level);
        for (int i = chain.size() - 1; i >= 0; i--) {
            names.add(chain.get(i).caliberName());
        }
        return String.join(" → ", names);
    }

    private static Map<String, Object> facetsDoc(CaliberFacets f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", f.level());
        m.put("window_from", f.windowFrom() == null ? null : f.windowFrom().toString());
        m.put("window_to", f.windowTo() == null ? null : f.windowTo().toString());
        m.put("exclusions", f.exclusions());
        return m;
    }

    /** 拒绝原因键的格式是「编码 v版本号」，拆回两段供界面展示。 */
    private static String codeOf(String key) {
        int p = key.lastIndexOf(" v");
        return p < 0 ? key : key.substring(0, p);
    }

    private static int versionOf(String key) {
        int p = key.lastIndexOf(" v");
        if (p < 0) {
            return 0;
        }
        try {
            return Integer.parseInt(key.substring(p + 2).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}