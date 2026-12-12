package com.hospital.metricdict.rule;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 发布前的规则闸门：把「规则跑不起来」和「规则跑过了、没问题」分成两件可核对的事，
 * 任一「跑不起来」都直接阻断发布并给出恢复路径。
 *
 * <p>三类故障各归各的错误码，<b>绝不合并成同一条</b>——合并之后信息科只剩一句
 * 「规则有问题」，既不知道该去注册引擎、该去补文件，还是该去改语法：
 * <ul>
 *   <li>{@link DictionaryErrorCode#MISSING_ENGINE}：扩展名没注册引擎。
 *       按参考实现的扩展名分发语义，<b>绝不退回默认引擎</b>——退回会让这条口径
 *       带着一条从没跑过的规则「通过校验」，而现场谁也看不出来；</li>
 *   <li>{@link DictionaryErrorCode#RULE_FILE_MISSING}：规则目录里没有这个文件，
 *       根本没进到分发阶段；</li>
 *   <li>{@link DictionaryErrorCode#RULE_SYNTAX_ERROR}：规则源码解析失败，
 *       同样一条都没跑。</li>
 * </ul>
 *
 * <p><b>不允许静默跳过</b>：{@link Report#covered()} 恒等于规则条数，
 * 每条规则要么落进 {@link Report#results()}，要么以一条 {@link Failure} 出现，
 * 不存在「没报错所以算过」的第三条路。文件缺失这一类走不到管线，
 * 由本闸门自己补一条规则审计（含空源码指纹），失败同样留痕。
 *
 * <p>失败与恢复各留一条审计：失败时记错误码与恢复提示，修好后重跑记
 * 「校验通过」——审计里前后两条一对照，就是这次阻断的完整经过。
 */
public final class RulePublishGate {

    /** 规则名为空时审计里用的占位名：失败不能因为「连名字都没有」就不留痕。 */
    static final String UNNAMED_RULE = "(未命名规则)";

    private final RulePipeline pipeline;
    private final RuleAuditRepository audits;
    private final Path ruleRoot;

    /**
     * @param pipeline  已按需 {@link RulePipeline#withAudit} 的执行管线
     * @param audits    规则审计仓储；缺省时本闸门只返回应写的审计行，不落库
     * @param ruleRoot  规则目录（发布前校验的规则文件都从这里取）
     */
    public RulePublishGate(RulePipeline pipeline, RuleAuditRepository audits, Path ruleRoot) {
        if (pipeline == null) {
            throw new IllegalArgumentException("规则闸门需要一个执行管线");
        }
        if (ruleRoot == null) {
            throw new DictionaryException(DictionaryErrorCode.RULE_FILE_MISSING,
                    "规则目录未配置：请设置规则目录（生产值来自环境变量 DICT_RULE_DIR），"
                            + "否则发布前无从判断该跑哪些规则");
        }
        this.pipeline = pipeline;
        this.audits = audits;
        this.ruleRoot = ruleRoot;
    }

    /**
     * 一条规则的执行故障：文件缺失 / 引擎缺失 / 语法损坏。
     *
     * @param ruleName     规则文件名（不含目录），与 {@link Failure#code()} 一起报给现场
     * @param extension    应分发到的扩展名；文件缺失时可能为空
     * @param code         稳定错误码，三类故障互不合并
     * @param message      可读说明（不含本机绝对路径与任何凭据）
     * @param recoveryHint 恢复路径：补文件 / 注册引擎 / 改语法，写清楚谁来做什么
     */
    public record Failure(String ruleName, String extension, DictionaryErrorCode code,
                          String message, String recoveryHint) {

        public String line() {
            return "[%s] 规则 %s（扩展名 %s）%s：%s 恢复路径：%s"
                    .formatted(code.name(), ruleName, extension == null || extension.isBlank() ? "无" : extension,
                            code.defaultMessage(), message, recoveryHint);
        }
    }

    /**
     * 一次闸门检查的完整结论。
     *
     * @param failures    执行期故障（规则没跑起来），逐条带错误码与恢复路径
     * @param results     进入管线的规则执行结果（含校验违规）
     * @param audits      本次产生的规则审计行
     * @param totalRules  本次声明要检查的规则条数
     */
    public record Report(List<Failure> failures, List<RulePipelineResult> results,
                         List<RuleAuditEntry> audits, int totalRules) {

        public Report {
            failures = List.copyOf(failures);
            results = List.copyOf(results);
            audits = List.copyOf(audits);
        }

        /** 有故障或命中违规即阻断发布；两者都是「没通过」，但成因不同，界面要分开显示。 */
        public boolean blocksPublish() {
            return !failures.isEmpty() || results.stream().anyMatch(RulePipelineResult::blocked);
        }

        public boolean passed() {
            return !blocksPublish();
        }

        /** 本次真正分发到引擎执行过的规则条数（含分发后才发现引擎缺失的）。 */
        public int dispatched() {
            return results.size();
        }

        /** 真正跑完并给出校验结论的规则条数：引擎缺失或语法损坏的不算。 */
        public int evaluated() {
            return (int) results.stream().filter(r -> r.errorCode() == null).count();
        }

        /**
         * 没进到分发阶段的故障条数（规则文件读不到、或命名不合法）。
         *
         * <p>与 {@link #failures()} 的区别：后者还包括「进到分发后才发现引擎缺失 /
         * 语法损坏」的故障，那类规则同时出现在 {@link #results()} 里，
         * 若一并计入会让同一条规则被数两遍、{@link #covered()} 误判为漏了规则。
         */
        private int undispatchedFailures() {
            int count = failures.size();
            for (RulePipelineResult r : results) {
                for (Failure f : failures) {
                    if (f.ruleName() != null && f.ruleName().equals(r.ruleName())) {
                        count--;
                        break;
                    }
                }
            }
            return count;
        }

        /** 每条规则都被点名了：要么进了 results，要么以一条故障出现，无一遗漏。 */
        public boolean covered() {
            return dispatched() + undispatchedFailures() == totalRules;
        }

        /** 既没执行也没报出故障的规则条数；恒为 0 时才算没漏。 */
        public int uncovered() {
            return totalRules - dispatched() - undispatchedFailures();
        }

        /** 没注册引擎的扩展名去重清单——按扩展名分发时，一次就能报全缺哪几个。 */
        public List<String> missingExtensions() {
            Set<String> out = new LinkedHashSet<>();
            for (Failure f : failures) {
                if (f.code() == DictionaryErrorCode.MISSING_ENGINE && f.extension() != null && !f.extension().isBlank()) {
                    out.add(f.extension());
                }
            }
            return List.copyOf(out);
        }

        /** 校验违规（规则跑起来了、但结论是不通过）。 */
        public List<String> violations() {
            List<String> out = new ArrayList<>();
            for (RulePipelineResult r : results) {
                for (String v : r.violations()) {
                    out.add(r.ruleName() + "：" + v);
                }
            }
            return out;
        }

        /** 界面与工单上的可读结论。 */
        public String summary() {
            if (failures.isEmpty()) {
                return violations().isEmpty()
                        ? "规则校验通过（%d 条规则均已执行）".formatted(dispatched())
                        : "规则校验未通过：" + String.join("；", violations());
            }
            return "规则未跑起来，已阻断发布（%d 条故障 / 共 %d 条规则）：%s"
                    .formatted(failures.size(), totalRules, String.join("；", failures.stream().map(Failure::line).toList()));
        }
    }

    /**
     * 发布前检查：逐条加载并执行规则，返回结论（不抛异常，便于界面渲染）。
     *
     * @param ruleFiles 规则文件名列表；<b>不允许为空</b>，空列表等于「一条规则都不跑就发布」
     * @param facts     被校验的口径事实
     * @param operator  操作人，写入规则审计
     */
    public Report check(List<String> ruleFiles, Map<String, Object> facts, String operator, Instant at) {
        if (ruleFiles == null || ruleFiles.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.RULE_FILE_MISSING,
                    "发布前未配置任何校验规则：一条规则都不跑就置已发布，等于让未经验证的口径生效");
        }
        List<Failure> failures = new ArrayList<>();
        List<RulePipelineResult> results = new ArrayList<>();
        List<RuleAuditEntry> auditEntries = new ArrayList<>();

        for (String file : ruleFiles) {
            String fileName = file == null ? "" : file.trim();
            String extension = extensionOf(fileName);
            RuleSource source;
            try {
                source = load(fileName);
            } catch (DictionaryException e) {
                // 加载阶段（缺文件 / 扩展名不合法）不进入管线，但同样要留审计：
                // 「当时规则根本没跑起来」这件事必须查得到
                Failure failure = new Failure(fileName, extension, e.errorCode(), e.getMessage(),
                        recoveryHint(e.errorCode(), fileName, extension));
                failures.add(failure);
                auditEntries.add(writeLoadFailureAudit(failure, operator, at));
                continue;
            }
            RulePipelineResult result = pipeline.run(source, extension, facts, operator, at);
            results.add(result);
            auditEntries.addAll(result.auditEntries());
            if (result.errorCode() != null) {
                failures.add(new Failure(fileName, extension, result.errorCode(), result.errorMessage(),
                        recoveryHint(result.errorCode(), fileName, extension)));
            }
        }
        return new Report(failures, results, auditEntries, ruleFiles.size());
    }

    public Report check(List<String> ruleFiles, Map<String, Object> facts, String operator) {
        return check(ruleFiles, facts, operator, Instant.now());
    }

    /** 已注册引擎的扩展名清单，供界面上提示「当前支持哪些后缀」。 */
    public List<String> registeredExtensions() {
        return pipeline.registry().registeredExtensions();
    }

    /** 按文件名后缀取分发扩展名；无后缀返回空串（后续按引擎缺失显式报错，不静默挑一个）。 */
    static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 || dot == fileName.length() - 1 ? "" : fileName.substring(dot + 1).trim();
    }

    private RuleSource load(String fileName) {
        if (fileName.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.RULE_FILE_MISSING,
                    "规则文件名为空：无法在规则目录 %s 下定位待执行规则".formatted(displayRoot()));
        }
        if (extensionOf(fileName).isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "规则文件 '%s' 没有扩展名：按扩展名分发引擎，无扩展名无从判断该由哪个引擎执行，"
                            + "请改名为 <规则名>.<已注册扩展名>（当前已注册：%s）"
                            .formatted(fileName, pipeline.registry().registeredExtensions()));
        }
        Path candidate;
        try {
            candidate = ruleRoot.resolve(fileName).normalize();
        } catch (InvalidPathException e) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "规则文件名 '%s' 不是合法路径".formatted(fileName));
        }
        if (!candidate.startsWith(ruleRoot.normalize())) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "规则文件名 '%s' 越出规则目录 %s：只允许读取规则目录下的规则文件".formatted(fileName, displayRoot()));
        }
        if (!Files.isRegularFile(candidate)) {
            throw new DictionaryException(DictionaryErrorCode.RULE_FILE_MISSING,
                    "规则目录 %s 下找不到规则文件 '%s'（不存在或不是普通文件），未分发到任何引擎"
                            .formatted(displayRoot(), fileName));
        }
        String text;
        try {
            text = Files.readString(candidate, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new DictionaryException(DictionaryErrorCode.RULE_FILE_MISSING,
                    "规则文件 '%s' 无法读取（%s），未分发到任何引擎".formatted(fileName, e.getMessage()));
        }
        return new RuleSource(fileName, text);
    }

    /**
     * 失败也写审计：空源码指纹代表「这条规则压根没被读到」。
     *
     * <p>规则名缺失时用占位名落库——这条失败同样得查得到，
     * 不能因为「连文件名都没有」就把它从审计里漏掉。
     */
    private RuleAuditEntry writeLoadFailureAudit(Failure failure, String operator, Instant at) {
        String ruleName = failure.ruleName() == null || failure.ruleName().isBlank()
                ? UNNAMED_RULE : failure.ruleName();
        String extension = failure.extension() == null ? "" : failure.extension();
        String fingerprint = RuleFingerprint.sha1("");
        String note = "规则 " + ruleName + " · 未分发到任何引擎 · 未编译";
        String conclusion = failure.code().name() + "：" + failure.message();
        if (audits == null) {
            return new RuleAuditEntry(0L, ruleName, extension,
                    fingerprint, note, RuleAuditEntry.ACTION_VALIDATE, RuleAuditEntry.RULE_LEVEL,
                    conclusion, operator == null ? "unknown" : operator, at);
        }
        return audits.append(ruleName, extension, fingerprint, note,
                RuleAuditEntry.ACTION_VALIDATE, RuleAuditEntry.RULE_LEVEL, conclusion, operator, at);
    }

    private String recoveryHint(DictionaryErrorCode code, String fileName, String extension) {
        return switch (code) {
            case MISSING_ENGINE -> "扩展名 '%s' 尚未注册引擎（当前已注册：%s）；"
                    .formatted(extension == null || extension.isBlank() ? "无" : extension,
                            pipeline.registry().registeredExtensions())
                    + "请由信息科注册该扩展名的引擎，或把规则文件改名为已注册扩展名后重跑。"
                    + "系统不会退回默认引擎顶替这条规则";
            case RULE_FILE_MISSING -> "请确认规则文件 '%s' 已随规则目录 %s 下发，补齐后重跑；"
                    .formatted(fileName, displayRoot())
                    + "本次失败未产生任何校验结论，也未连出任何派生依赖边";
            case RULE_SYNTAX_ERROR -> "请修正规则文件 '%s' 的语法（错误消息里带行号）后重跑；"
                    .formatted(fileName)
                    + "解析不过的规则一条都没跑，不会连出派生依赖边";
            case INVALID_FIELD -> "请修正规则文件 '%s' 的命名或路径后重跑".formatted(fileName);
            default -> "请按错误消息处理后重跑；重跑成功前不得发布";
        };
    }

    /** 绝对路径不进消息：规则目录对外只显示配置项名与相对位置。 */
    private String displayRoot() {
        return ruleRoot.isAbsolute() ? "规则目录（环境变量 DICT_RULE_DIR 指定的目录）" : ruleRoot.toString();
    }
}