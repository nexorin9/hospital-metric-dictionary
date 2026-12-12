package com.hospital.metricdict.expand;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.DriverManagerDataSource;
import com.hospital.metricdict.caliber.SampleCaliberLoader;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.rule.RuleScriptEngineRegistry;
import com.hospital.metricdict.rule.RuleSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 主干入口：一条展开表达式 → 一份可核对的候选口径清单。
 *
 * <p>调用链（与参考实现一致，主路径未改写，只换了业务语义）：
 * <pre>
 *   表达式文本
 *     → ExpandParser.parse        结构化选项树（并列 / 嵌套 / 引号 / 转义）
 *     → FacetMapper.from          口径层级 + 时间窗 + 排除条件
 *     → RuleScriptEngineRegistry  按扩展名分发引擎、按 SHA-1 指纹复用编译产物
 *     → CaliberSelector.select    逐条筛选并跑发布前校验规则
 *     → out/candidates.json       含 caliber_text 与生效期间，可直接给信息科核对
 * </pre>
 *
 * <p>退出码：0 正常出候选；3 规则缺失/语法非法/整体阻断；4 规则通过但候选为空。
 */
public final class ExpandRunMain {

    /** 院内脱敏样例口径（类别级定义，不含真实业务标识），仅用于跑通主干。 */
    public static final String SAMPLE_CALIBERS = "sample-data/calibers.json";
    /** 院内发布前校验规则，行式语法。 */
    public static final String SAMPLE_RULES = "sample-data/calibers.rules.linecheck";

    private static final int EXIT_OK = 0;
    private static final int EXIT_BLOCKED = 3;
    private static final int EXIT_NO_CANDIDATE = 4;

    public static void main(String[] args) throws IOException {
        Cli cli = Cli.parse(args);
        try {
            System.exit(run(cli));
        } catch (DictionaryException e) {
            System.err.println("[阻断] %s：%s".formatted(e.code(), e.getMessage()));
            writeBlocked(cli, e);
            System.exit(EXIT_BLOCKED);
        }
    }

    /** 跑一次主干并落盘候选清单，返回进程退出码。供命令行与测试共用。 */
    public static int run(Cli cli) throws IOException {
        OptionNode parsed = ExpandParser.parse(cli.expression());
        CaliberFacets facets = FacetMapper.from(parsed);

        CaliberRepository repo = openRepository(cli);
        RuleScriptEngineRegistry registry = RuleScriptEngineRegistry.withDefaults();
        RuleSource rules = new RuleSource(cli.rulesName(), readRules(cli));

        CaliberSelector.Selection selection =
                new CaliberSelector(repo, registry).select(repo.expansionCandidates(), facets, rules, cli.extension());

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("expression", cli.expression());
        doc.put("parsed_form", parsed.isNestedForm() ? "嵌套括号形式" : "并列选项形式");
        doc.put("facets", facetsDoc(facets));
        doc.put("rule", ruleDoc(cli, rules, selection, registry));
        doc.put("blocked", false);
        doc.put("candidate_count", selection.accepted().size());
        doc.put("candidates", selection.accepted().stream().map(ExpandRunMain::caliberDoc).toList());
        doc.put("rejected", selection.rejected());
        doc.put("warnings", selection.warnings());
        writeOut(cli, doc);

        printConsole(cli, parsed, facets, selection);
        return selection.accepted().isEmpty() ? EXIT_NO_CANDIDATE : EXIT_OK;
    }

    private static CaliberRepository openRepository(Cli cli) {
        String url = cli.dbUrl();
        String user = cli.dbUser();
        String password = cli.dbPassword();
        if (cli.useSample()) {
            // 样例模式：每次运行开一个独立的内存库 + 脱敏样例制品，跑完即弃，不接触院内库。
            // 库名带随机后缀，避免同一 JVM 内多次运行时撞上已入库的 (caliber_code, version)。
            url = "jdbc:h2:mem:metricdict_sample_" + java.util.UUID.randomUUID().toString().replace("-", "")
                    + ";DB_CLOSE_DELAY=-1;MODE=LEGACY";
            user = "sa";
            password = "";
        }
        CaliberRepository repo = new CaliberRepository(new DriverManagerDataSource(url, user, password));
        repo.initSchema();
        if (cli.useSample()) {
            repo.saveAll(SampleCaliberLoader.loadFromClasspath(SAMPLE_CALIBERS));
        }
        return repo;
    }

    private static String readRules(Cli cli) throws IOException {
        if (cli.rulesFile() != null) {
            return Files.readString(Paths.get(cli.rulesFile()), StandardCharsets.UTF_8);
        }
        ClassLoader cl = ExpandRunMain.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(SAMPLE_RULES)) {
            if (in == null) {
                throw new DictionaryException(DictionaryErrorCode.RULE_SYNTAX_ERROR,
                        "找不到规则文件 '%s'，请用 --rules 指定规则文件路径", SAMPLE_RULES);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Object> facetsDoc(CaliberFacets f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", f.level());
        m.put("window_from", f.windowFrom() == null ? null : f.windowFrom().toString());
        m.put("window_to", f.windowTo() == null ? null : f.windowTo().toString());
        m.put("exclusions", f.exclusions());
        return m;
    }

    private static Map<String, Object> ruleDoc(Cli cli, RuleSource rules, CaliberSelector.Selection s,
                                               RuleScriptEngineRegistry registry) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", rules.name());
        m.put("extension", cli.extension());
        m.put("registered_engines", registry.registeredExtensions());
        m.put("fingerprint", s.fingerprint());
        m.put("cache_hit", s.cacheHit());
        return m;
    }

    private static Map<String, Object> caliberDoc(Caliber c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("caliber_code", c.caliberCode());
        m.put("version", c.version());
        m.put("caliber_name", c.caliberName());
        m.put("parent_code", c.parentCode());
        m.put("caliber_text", c.caliberText());
        m.put("effective_from", c.effectiveFrom() == null ? null : c.effectiveFrom().toString());
        m.put("effective_to", c.effectiveTo() == null ? null : c.effectiveTo().toString());
        m.put("status", c.status().name());
        m.put("declared_downstream", c.declaredDownstream());
        return m;
    }

    private static void printConsole(Cli cli, OptionNode parsed, CaliberFacets facets,
                                    CaliberSelector.Selection s) {
        System.out.println("口径展开：%s".formatted(cli.expression()));
        System.out.println("  解析形式：%s，选项 %s".formatted(
                parsed.isNestedForm() ? "嵌套括号" : "并列选项", String.join("/", parsed.optionNames())));
        System.out.println("  口径层级：%s；时间窗：%s ~ %s；排除条件：%s".formatted(
                facets.level() == null ? "不限" : facets.level(),
                facets.windowFrom() == null ? "不限" : facets.windowFrom(),
                facets.windowTo() == null ? "不限" : facets.windowTo(),
                facets.exclusions().isEmpty() ? "无" : String.join(",", facets.exclusions())));
        System.out.println("  校验规则：%s（引擎 %s，指纹 %s，缓存命中 %s）".formatted(
                cli.rulesName(), cli.extension(), s.fingerprint(), s.cacheHit()));
        System.out.println("  候选口径：%d 条".formatted(s.accepted().size()));
        for (Caliber c : s.accepted()) {
            System.out.println("    - %s v%d %s [%s ~ %s] %s".formatted(
                    c.caliberCode(), c.version(), c.caliberName(), c.effectiveFrom(),
                    c.effectiveTo() == null ? "现行" : c.effectiveTo(), c.status()));
        }
        s.rejected().forEach((k, v) -> System.out.println("    × %s：%s".formatted(k, String.join("；", v))));
        s.warnings().forEach(w -> System.out.println("    ! %s".formatted(w)));
        System.out.println("  候选清单已写入：%s".formatted(cli.out()));
    }

    private static void writeOut(Cli cli, Map<String, Object> doc) throws IOException {
        Path out = Paths.get(cli.out());
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        ObjectMapper mapper = new ObjectMapper();
        mapper.enable(SerializationFeature.INDENT_OUTPUT);
        Files.writeString(out, mapper.writeValueAsString(doc), StandardCharsets.UTF_8);
    }

    /** 规则跑不起来时同样落盘一份可核对的失败产物，不静默退出。 */
    private static void writeBlocked(Cli cli, DictionaryException e) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("expression", cli.expression());
        doc.put("blocked", true);
        doc.put("error_code", e.code());
        doc.put("error_message", e.getMessage());
        doc.put("candidate_count", 0);
        doc.put("candidates", List.of());
        try {
            writeOut(cli, doc);
        } catch (IOException io) {
            System.err.println("失败产物写出失败：" + io.getMessage());
        }
    }

    /** 命令行参数。默认使用脱敏样例制品与内存库，院内凭据一律从环境变量注入。 */
    public record Cli(String expression, String rulesFile, String rulesName, String extension,
                      String out, boolean useSample, String dbUrl, String dbUser, String dbPassword) {

        public static Cli parse(String[] args) {
            Map<String, String> opt = new LinkedHashMap<>();
            for (int i = 0; i < args.length; i++) {
                if (!args[i].startsWith("--")) {
                    throw new IllegalArgumentException(
                            ("无法识别的参数 '%s'，本命令只接受 --key value 形式").formatted(args[i]));
                }
                String key = args[i].substring(2);
                if (key.equals("sample")) {
                    opt.put(key, "true");
                } else {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException(("参数 --%s 缺少取值").formatted(key));
                    }
                    opt.put(key, args[++i]);
                }
            }
            String expression = opt.get("expression");
            String expressionFile = opt.get("expression-file");
            if (expression == null && expressionFile != null) {
                try {
                    expression = Files.readString(Paths.get(expressionFile), StandardCharsets.UTF_8).strip();
                } catch (IOException e) {
                    throw new IllegalArgumentException("读取表达式文件 '%s' 失败：%s"
                            .formatted(expressionFile, e.getMessage()), e);
                }
            }
            if (expression == null || expression.isBlank()) {
                throw new IllegalArgumentException("缺少展开表达式：请用 --expression \"...\" 或 --expression-file <路径>");
            }
            String rules = opt.get("rules");
            boolean sample = !"false".equals(opt.get("sample"));
            List<String> known = List.of("expression", "expression-file", "rules", "extension", "out", "sample");
            for (String k : opt.keySet()) {
                if (!known.contains(k)) {
                    throw new IllegalArgumentException("未知参数 --%s，可用参数：%s".formatted(k, known));
                }
            }
            return new Cli(expression, rules,
                    rules == null ? SAMPLE_RULES : Paths.get(rules).getFileName().toString(),
                    opt.getOrDefault("extension", rules == null ? "linecheck" : extensionOf(rules)),
                    opt.getOrDefault("out", "out/candidates.json"), sample,
                    opt.getOrDefault("db-url", env("DB_URL")),
                    opt.getOrDefault("db-user", env("DB_USER")),
                    opt.getOrDefault("db-password", env("DB_PASSWORD")));
        }

        /** 扩展名即引擎分发依据：取规则文件名最后一个点之后的片段。 */
        static String extensionOf(String path) {
            String name = Paths.get(path).getFileName().toString();
            int dot = name.lastIndexOf('.');
            return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1);
        }

        private static String env(String key) {
            String v = System.getenv(key);
            return v == null ? "" : v;
        }
    }

    /** 便捷入口（测试与后续 Web 面复用）：按表达式跑一次，返回写盘路径。 */
    public static String runSample(String expression) throws IOException {
        Cli cli = new Cli(expression, null, SAMPLE_RULES, "linecheck", "out/candidates.json", true, "", "", "");
        run(cli);
        return cli.out();
    }

    private ExpandRunMain() {
    }
}
