package com.hospital.metricdict.bench;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.DriverManagerDataSource;
import com.hospital.metricdict.expand.ExpandRunMain;
import com.hospital.metricdict.expand.ExpandService;
import com.hospital.metricdict.graph.DerivedDependencySource;
import com.hospital.metricdict.impact.ChangeImpactService;
import com.hospital.metricdict.rule.DerivedEdgeSet;
import com.hospital.metricdict.rule.RuleScriptEngineRegistry;
import com.hospital.metricdict.rule.RuleSource;
import com.hospital.metricdict.terms.TerminologyClient;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 容量与存储演进基准：在 1 万条口径量级的脱敏数据集上，给展开、影响分析与候选集
 * 查询三条主路径量出可复核的 P50/P95，并核对索引是否真的被走上。
 *
 * <p>数据留在内存 H2（{@code jdbc:h2:mem:}），只属<b>测试数据层</b>；它不是最终
 * 对接面，也不接触院内库。院内凭据一律从环境变量注入，基准里一处硬编码都没有。
 */
public final class ScaleBenchmark {

    /**
     * 展开用的表达式：只给时间窗、<b>不带层级</b>。
     *
     * <p>这是有意的——带层级条件时，筛选会对每条候选逐条回溯祖先，等于把
     * 「1 万条候选」放大成「1 万次祖先查询」，量到的是回溯的代价而不是展开本身的。
     * 层级场景的提示由 {@link TuningAdvisor} 单列，不混进本条主路径基准。
     */
    public static final String EXPRESSION = "window: 2022-01-01/2024-12-31";

    /** 今天取固定日期，不读系统时钟——换天重跑，基准数字才可比。 */
    private static final LocalDate TODAY = LocalDate.of(2024, 6, 30);

    private static final int CANDIDATE_WARMUP = 3;
    private static final int CANDIDATE_RUNS = 30;
    private static final int EXPAND_WARMUP = 3;
    private static final int EXPAND_RUNS = 12;
    private static final int IMPACT_WARMUP = 2;
    private static final int IMPACT_RUNS = 10;

    private final ScaleDataset.Dataset dataset;
    private final DataSource dataSource;
    private final CaliberRepository repository;
    private final ExpandService expandService;
    private final ChangeImpactService impactService;
    private final List<String> impactSamples;
    private int impactCursor;

    private ScaleBenchmark(ScaleDataset.Dataset dataset, DataSource dataSource,
                           CaliberRepository repository, ExpandService expandService,
                           ChangeImpactService impactService, List<String> impactSamples) {
        this.dataset = dataset;
        this.dataSource = dataSource;
        this.repository = repository;
        this.expandService = expandService;
        this.impactService = impactService;
        this.impactSamples = impactSamples;
    }

    /**
     * 起一份内存库，把数据集灌进去，接上展开与影响分析两条主路径。
     *
     * @param size 数据集条数
     * @param seed 生成种子
     */
    public static ScaleBenchmark open(int size, long seed) throws IOException {
        ScaleDataset.Dataset data = ScaleDataset.generate(size, seed);
        String url = "jdbc:h2:mem:metricdict_bench_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1;MODE=LEGACY";
        DataSource ds = new DriverManagerDataSource(url, "sa", "");

        CaliberRepository repo = new CaliberRepository(ds);
        repo.initSchema();
        repo.saveAll(data.calibers());

        RuleScriptEngineRegistry registry = RuleScriptEngineRegistry.withDefaults();
        RuleSource rules = new RuleSource(ExpandRunMain.SAMPLE_RULES, readRules());
        ExpandService expand = new ExpandService(repo, registry, rules, "linecheck",
                // 术语对照端点只从环境变量读；没配就如实记「未配置对接端点」，不伪造连通。
                TerminologyClient.fromEnv(env("TERMINOLOGY_BASE_URL"), env("TERMINOLOGY_TOKEN"),
                        Duration.ofSeconds(2)),
                TODAY);

        DerivedDependencySource derived = () -> data.derivedSets().stream()
                .map(DerivedEdgeSet::derivedEdges).flatMap(List::stream).toList();
        ChangeImpactService impact = ChangeImpactService.readOnly(repo, derived);

        return new ScaleBenchmark(data, ds, repo, expand, impact, sampleCodes(data, IMPACT_RUNS));
    }

    /** 默认规模（1 万条）的基准。 */
    public static ScaleBenchmark openDefault() throws IOException {
        return open(ScaleDataset.DEFAULT_SIZE, 20240108L);
    }

    /**
     * 跑全部三条路径并核对索引，返回可落盘的报告。
     *
     * @param overrides 场景 → 收紧后的 P95 上限；为空则用 {@link Scenario} 上的默认阈值。
     *                  传一个明显偏小的阈值就能验证「超阈值 → 出提示」这条路径确实走得到。
     */
    public BenchmarkReport run(Map<Scenario, Double> overrides) {
        List<IndexProbe.Hit> hits = IndexProbe.probe(dataSource);
        int candidateCount = repository.expansionCandidates().size();
        TuningAdvisor advisor = new TuningAdvisor(dataset, candidateCount, hits);

        ScenarioResult candidate = measure(Scenario.CANDIDATE_QUERY,
                () -> repository.expansionCandidates().size(), CANDIDATE_WARMUP, CANDIDATE_RUNS,
                "取全库非废止口径 " + candidateCount + " 条", overrides);
        ScenarioResult expand = measure(Scenario.EXPAND,
                () -> expandService.expandExpression(EXPRESSION).getCandidateCount(), EXPAND_WARMUP, EXPAND_RUNS,
                "表达式「" + EXPRESSION + "」逐条判定 " + candidateCount + " 条候选", overrides);
        ScenarioResult impact = measure(Scenario.IMPACT, this::nextImpact,
                IMPACT_WARMUP, IMPACT_RUNS,
                "对 " + impactSamples.size() + " 条抽样口径各做一次（节点 " + distinctCodes()
                        + "、边 " + dataset.totalEdgeCount() + "）", overrides);

        List<ScenarioResult> results = List.of(
                withHints(candidate, advisor), withHints(expand, advisor), withHints(impact, advisor));
        return new BenchmarkReport(dataset, results, hits);
    }

    /** 用默认阈值跑一遍。 */
    public BenchmarkReport run() {
        return run(Map.of());
    }

    /** 每轮影响分析换一个被查口径，避免只测到一条链的深度。 */
    private int nextImpact() {
        String code = impactSamples.get(impactCursor++ % impactSamples.size());
        return impactService.impactOf(code).directEntries().size();
    }

    private ScenarioResult withHints(ScenarioResult result, TuningAdvisor advisor) {
        return new ScenarioResult(result.scenario(), result.stats(), result.threshold(),
                result.workload(), advisor.advise(result));
    }

    private ScenarioResult measure(Scenario scenario, Timed task, int warmup, int runs,
                                   String workload, Map<Scenario, Double> overrides) {
        for (int i = 0; i < warmup; i++) {
            task.run();
        }
        long[] samples = new long[runs];
        for (int i = 0; i < runs; i++) {
            long startedAt = System.nanoTime();
            task.run();
            samples[i] = System.nanoTime() - startedAt;
        }
        double threshold = overrides.getOrDefault(scenario, scenario.p95ThresholdMs());
        return new ScenarioResult(scenario, LatencyStats.of(samples), threshold, workload, List.of());
    }

    private int distinctCodes() {
        return (int) dataset.calibers().stream().map(Caliber::caliberCode).distinct().count();
    }

    /** 从数据集里等距抽样若干口径作为影响分析的被查对象。 */
    private static List<String> sampleCodes(ScaleDataset.Dataset data, int n) {
        List<String> codes = data.calibers().stream()
                .map(Caliber::caliberCode).distinct().sorted().toList();
        if (codes.size() <= n) {
            return codes;
        }
        List<String> picked = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            picked.add(codes.get((int) Math.round(i * (codes.size() - 1.0) / (n - 1.0))));
        }
        return picked;
    }

    private static String readRules() throws IOException {
        ClassLoader cl = ScaleBenchmark.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(ExpandRunMain.SAMPLE_RULES)) {
            if (in == null) {
                throw new IOException("找不到规则资源：" + ExpandRunMain.SAMPLE_RULES);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String env(String key) {
        String v = System.getenv(key);
        return v == null ? "" : v;
    }

    /** 一次可计时的动作。 */
    private interface Timed {
        int run();
    }
}