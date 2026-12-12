package com.hospital.metricdict.config;

import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberWorkflowService;
import com.hospital.metricdict.caliber.DriverManagerDataSource;
import com.hospital.metricdict.caliber.SampleCaliberLoader;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.events.MetricEventChannel;
import com.hospital.metricdict.expand.ExpandRunMain;
import com.hospital.metricdict.expand.ExpandService;
import com.hospital.metricdict.integration.MasterDataPublishService;
import com.hospital.metricdict.integration.MasterDataWriteBackClient;
import com.hospital.metricdict.integration.WriteBackReplayQueue;
import com.hospital.metricdict.integration.WriteBackReplayQueueRepository;
import com.hospital.metricdict.mapping.MappingConfirmationRepository;
import com.hospital.metricdict.mapping.MappingConfirmService;
import com.hospital.metricdict.metrics.InMemoryMetrics;
import com.hospital.metricdict.metrics.Metrics;
import com.hospital.metricdict.metrics.RuntimeMetricKey;
import com.hospital.metricdict.metrics.RuntimeSummaryService;
import com.hospital.metricdict.ledger.LedgerAssembler;
import com.hospital.metricdict.ledger.LedgerBatchProvider;
import com.hospital.metricdict.policy.PathThresholdPolicy;
import com.hospital.metricdict.rule.RuleScriptEngineRegistry;
import com.hospital.metricdict.rule.RuleSource;
import com.hospital.metricdict.terms.TerminologyClient;
import com.hospital.metricdict.unmapped.UnmappedDispositionAuditRepository;
import com.hospital.metricdict.web.HeaderScanRun;
import com.hospital.metricdict.web.MatchReportProvider;
import com.hospital.metricdict.web.PendingMappingService;
import com.hospital.metricdict.web.UnmappedListProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.Map;

/**
 * 院内口径字典服务的依赖装配。
 *
 * <p>三条集成面在这里落位，凭据与端点全部来自环境变量：
 * <ul>
 *   <li><b>集成面 A（只读）</b>：{@code DB_URL} / {@code DB_USER} / {@code DB_PASSWORD} 指向院内报表库；
 *       未配置时服务<b>不静默起一个本地库顶上</b>，而是启动即失败并写明该配哪个变量。</li>
 *   <li><b>集成面 B（术语服务）</b>：{@code FHIR_TERMINOLOGY_BASE} / {@code FHIR_TERMINOLOGY_TOKEN}；
 *       未配置不报错（术语对照是可选增强），但每次查询都会带 {@code TERMS_NOT_CONFIGURED} 明示。</li>
 *   <li><b>样例模式</b>：{@code DICT_SAMPLE_MODE=true} 时用内存库加载脱敏样例口径，
 *       仅供离线演示与自动化测试；它<b>不是</b>院内对接方式，界面上会标注。</li>
 * </ul>
 */
@Configuration
public class DictionaryConfiguration {

    /** 院内科务会讨论口径时按院内工作时间算「上个月」，与运行机器时区一致。 */
    @Bean
    public Clock dictionaryClock(@Value("${dict.zone:Asia/Shanghai}") String zone) {
        return Clock.system(ZoneId.of(zone));
    }

    /**
     * 院内口径字典存储。口径表、审计表、映射确认表、重放队列<b>共用这一份数据源</b>：
     * 分成几个连接池会出现「口径已发布、确认记录还没落」的窗口，重启后人对不上账。
     */
    @Bean
    public DataSource dictionaryDataSource(@Value("${spring.datasource.url:}") String url,
                                           @Value("${spring.datasource.username:}") String user,
                                           @Value("${spring.datasource.password:}") String password,
                                           @Value("${dict.sample-mode:false}") boolean sampleMode) {
        // 样例模式是显式开关：只有 DICT_SAMPLE_MODE=true 才允许用内存库 + 脱敏样例制品起服务。
        // 默认路径下 DB_URL 为空就启动失败，绝不悄悄拿一个本地库顶替院内报表库。
        if (sampleMode) {
            return new DriverManagerDataSource(
                    "jdbc:h2:mem:metricdict_web_" + java.util.UUID.randomUUID().toString().replace("-", "")
                            + ";DB_CLOSE_DELAY=-1;MODE=LEGACY", "sa", "");
        }
        if (url == null || url.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.DB_NOT_CONFIGURED,
                    "院内口径字典存储未配置：请通过环境变量 DB_URL / DB_USER / DB_PASSWORD 指向院内报表库"
                            + "（只读账号），或显式设置 DICT_SAMPLE_MODE=true 以脱敏样例模式启动");
        }
        return new DriverManagerDataSource(url, user, password);
    }

    @Bean
    public CaliberRepository caliberRepository(DataSource dataSource,
                                               @Value("${dict.sample-mode:false}") boolean sampleMode) {
        CaliberRepository repo = new CaliberRepository(dataSource);
        repo.initSchema();
        if (sampleMode) {
            repo.saveAll(SampleCaliberLoader.loadFromClasspath(ExpandRunMain.SAMPLE_CALIBERS));
        }
        return repo;
    }

    @Bean
    public CaliberAuditRepository caliberAuditRepository(DataSource dataSource) {
        CaliberAuditRepository repo = new CaliberAuditRepository(dataSource);
        repo.initSchema();
        return repo;
    }

    @Bean
    public MappingConfirmationRepository mappingConfirmationRepository(DataSource dataSource) {
        MappingConfirmationRepository repo = new MappingConfirmationRepository(dataSource);
        repo.initSchema();
        return repo;
    }

    /**
     * 写回失败的重放队列，<b>落库</b>：条目跨服务重启仍可见，
     * 否则重启一次就把「哪几笔没写回主数据」的线索弄丢了。
     */
    @Bean
    public WriteBackReplayQueue writeBackReplayQueue(DataSource dataSource) {
        WriteBackReplayQueueRepository repository = new WriteBackReplayQueueRepository(dataSource);
        repository.initSchema();
        return new WriteBackReplayQueue(repository);
    }

    @Bean
    public CaliberWorkflowService caliberWorkflowService(CaliberRepository calibers,
                                                        CaliberAuditRepository audits) {
        CaliberWorkflowService service = new CaliberWorkflowService(calibers, audits);
        service.initSchema();
        return service;
    }

    /**
     * 集成面 C（写回主数据）的客户端装配位。端点与凭据只从环境变量读
     * （{@code DICT_WRITE_BASE_URL} / {@code DICT_WRITE_TOKEN}），代码里不写死。
     *
     * <p>{@code @ConditionalOnMissingBean} 让自动化测试可以用 {@code @Primary} 注入
     * 协议替身，而生产默认装配仍然是「读环境变量指向真实端点」。
     */
    @Bean
    @ConditionalOnMissingBean(MasterDataWriteBackClient.class)
    public MasterDataWriteBackClient masterDataWriteBackClient() {
        return MasterDataWriteBackClient.fromEnv();
    }

    @Bean
    public MasterDataPublishService masterDataPublishService(MasterDataWriteBackClient client,
                                                             CaliberWorkflowService workflow,
                                                             WriteBackReplayQueue replayQueue) {
        return new MasterDataPublishService(client, workflow, replayQueue);
    }

    @Bean
    public MappingConfirmService mappingConfirmService(MappingConfirmationRepository confirmations,
                                                      MetricEventChannel events,
                                                      Clock clock) {
        return new MappingConfirmService(confirmations, events, clock);
    }

    /**
     * 四条匹配路径各自的置信度门槛（精确 0.90 / 别名 0.80 / 模式 0.55 / 模型 0.75）。
     *
     * <p>阈值是「这条候选够不够让人放心过目」的判据，因此<b>不能由代码写死</b>：
     * {@link PathThresholdPolicy} 装成 bean 而不是各处直接调
     * {@link PathThresholdPolicy#defaults()}，是为了让阈值变更走
     * {@link com.hospital.metricdict.policy.ThresholdPolicyService} 那条留审计的路径，
     * 并让界面用例能注入自己的档位。
     */
    @Bean
    @ConditionalOnMissingBean(PathThresholdPolicy.class)
    public PathThresholdPolicy pathThresholdPolicy() {
        return PathThresholdPolicy.defaults();
    }

    /** 待确认映射页的唯一状态推进者（确认走三段写回，退回只落审计）。 */
    @Bean
    public PendingMappingService pendingMappingService(MatchReportProvider reportProvider,
                                                       MappingConfirmationRepository confirmations,
                                                       CaliberRepository calibers,
                                                       CaliberAuditRepository audits,
                                                       MappingConfirmService confirmService,
                                                       MasterDataPublishService publishService,
                                                       PathThresholdPolicy policy,
                                                       Clock clock) {
        return new PendingMappingService(reportProvider, confirmations, calibers, audits,
                confirmService, publishService, policy, clock);
    }

    @Bean
    public RuleScriptEngineRegistry ruleScriptEngineRegistry() {
        return RuleScriptEngineRegistry.withDefaults();
    }

    @Bean
    public RuleSource prePublishRules() {
        String path = ExpandRunMain.SAMPLE_RULES;
        try (InputStream in = DictionaryConfiguration.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new DictionaryException(DictionaryErrorCode.RULE_SYNTAX_ERROR,
                        "找不到发布前校验规则 '%s'，候选集不得在规则缺席时放行".formatted(path));
            }
            return new RuleSource(path, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new DictionaryException(DictionaryErrorCode.RULE_SYNTAX_ERROR,
                    "读取发布前校验规则 '%s' 失败：%s".formatted(path, e.getMessage()), e);
        }
    }

    @Bean
    public TerminologyClient terminologyClient(@Value("${fhir.terminology.base:}") String base,
                                               @Value("${fhir.terminology.token:}") String token,
                                               @Value("${fhir.terminology.timeout-ms:3000}") long timeoutMs) {
        return TerminologyClient.fromEnv(base, token, Duration.ofMillis(Math.max(500, timeoutMs)));
    }

    /**
     * 表头扫描运行主路径：主屏候选口径集、待确认列表、导出对照表三处共用的那一次扫描。
     *
     * <p>表头来源（集成面 A 的院内报表视图，或院内交下来的表头文件）全部走环境变量；
     * 一个都没配时 {@link HeaderScanRun} 会诚实地返回「未产出」，页面据此显示
     * 「本批未产出挂载结果」，而不是渲染一张空表冒充「这批都挂上了」。
     */
    @Bean
    public HeaderScanRun headerScanRun(CaliberRepository calibers, PathThresholdPolicy policy) {
        return HeaderScanRun.fromEnv(calibers, policy);
    }

    /**
     * 主屏与清单页的取数实现：转发到 {@link HeaderScanRun} 那一次真实扫描。
     *
     * <p>两个 provider 各是一个薄壳而不是 {@code EMPTY}：{@link MatchReportProvider} 与
     * {@link UnmappedListProvider} 的 {@code findByView} 擦除后同签名，一个类实现不了两个。
     * 下面的 {@code EMPTY} 兜底保留，是为了 {@code @SpringBootTest} 在<b>完全不起</b>
     * 表头扫描的窄单测里也能起上下文；条件装配保证两者不会同时生效。
     */
    @Bean
    @ConditionalOnMissingBean(UnmappedListProvider.class)
    public UnmappedListProvider unmappedListProvider(HeaderScanRun run) {
        return HeaderScanRun.asUnmappedListProvider(run);
    }

    @Bean
    @ConditionalOnMissingBean(MatchReportProvider.class)
    public MatchReportProvider matchReportProvider(HeaderScanRun run) {
        return HeaderScanRun.asMatchReportProvider(run);
    }

    /**
     * 处置去向的登记台账。与确认记录共用同一份数据源：
     * 「这列为什么挂不上」和「科室后来拿它怎么办了」必须在同一次查询里读得到，
     * 否则导出的对照表上「处置状态」永远是「尚未处置」，评审时对不上账。
     */
    @Bean
    public UnmappedDispositionAuditRepository unmappedDispositionAuditRepository(DataSource dataSource) {
        UnmappedDispositionAuditRepository repo = new UnmappedDispositionAuditRepository(dataSource);
        repo.initSchema();
        return repo;
    }

    /**
     * 口径对照表批次的取数实现：把本批挂载结果、挂不上的列清单、口径字典、
     * 人工确认记录与处置台账缝成一份可导出的批次。
     *
     * <p>默认行为沿用主屏那条约定——两片数据没产出过就返回 {@link Optional#empty()}，
     * 导出页据此显示「本批未产出」，而不是给一张空表让人误以为对账已完成。
     */
    @Bean
    @ConditionalOnMissingBean(LedgerBatchProvider.class)
    public LedgerBatchProvider ledgerBatchProvider(MatchReportProvider reportProvider,
                                                    UnmappedListProvider listProvider,
                                                    LedgerAssembler assembler) {
        return viewName -> reportProvider.findByView(viewName)
                .map(report -> assembler.assemble(viewName, report,
                        listProvider.findByView(viewName).orElse(null)));
    }

    @Bean
    public LedgerAssembler ledgerAssembler(CaliberRepository calibers,
                                           MappingConfirmationRepository confirmations,
                                           UnmappedDispositionAuditRepository dispositions) {
        return new LedgerAssembler(calibers, confirmations, dispositions);
    }

    @Bean
    public ExpandService expandService(CaliberRepository repository,
                                      RuleScriptEngineRegistry registry,
                                      RuleSource prePublishRules,
                                      TerminologyClient terminologyClient,
                                      Clock clock,
                                      Metrics metrics) {
        return new ExpandService(repository, registry, prePublishRules,
                "linecheck", terminologyClient, LocalDate.now(clock), metrics);
    }

    /**
     * 运行指标注册口。默认进程内收集（{@link InMemoryMetrics}），随应用重启清零；
     * 接外部采集时只要另注册一个 {@link Metrics} 实现，本配置就整个让开
     * （{@code @ConditionalOnMissingBean}），业务代码一行不用改。
     *
     * <p>刻意<b>不</b>接任何外部监控 SDK：本轮指标只用于院内自看，出站依赖越少，
     * 部署时越不会因为监控端点连不上把业务一起拖下水。
     */
    @Bean
    @ConditionalOnMissingBean(Metrics.class)
    public Metrics runtimeMetrics() {
        return new InMemoryMetrics();
    }

    /**
     * 运行摘要的组装服务：记录型两项从 {@link Metrics} 读，采样型三项现场取。
     *
     * <p>三处取数各自都可能失败（没配术语端点、库表还没建、视图名没传），
     * 失败时返回「取不到 + 原因」而不是 0，也不是异常——这一页是给信息科开会时看的。
     */
    @Bean
    public RuntimeSummaryService runtimeSummaryService(Metrics metrics,
                                                      PendingMappingService pendingMappings,
                                                      TerminologyClient terminologyClient,
                                                      WriteBackReplayQueue replayQueue,
                                                      Clock clock) {
        Map<RuntimeMetricKey, RuntimeSummaryService.Gauge> gauges = new EnumMap<>(RuntimeMetricKey.class);
        gauges.put(RuntimeMetricKey.TERMINOLOGY_REACHABILITY, () -> {
            TerminologyClient.Check check = terminologyClient.check();
            return check.online()
                    ? RuntimeSummaryService.GaugeResult.ok(check.status(), "术语服务 " + check.baseUrl() + " 本次探测可达")
                    : RuntimeSummaryService.GaugeResult.unavailable(check.status() + "，术语服务本次不可用");
        });
        gauges.put(RuntimeMetricKey.REPLAY_QUEUE_BACKLOG, () -> {
            // 注入的是队列而不是 repository：队列本身就是 bean，这样摘要读到的
            // 就是写回主路径正在用的那一份状态，不会出现两份 repository 各数各的。
            int backlog = replayQueue.size();
            return backlog == 0
                    ? RuntimeSummaryService.GaugeResult.ok("0 条", "写回院内主数据后没有待重放记录")
                    : RuntimeSummaryService.GaugeResult.ok(backlog + " 条", "写回失败后还挂着待重放的条数");
        });

        Map<RuntimeMetricKey, RuntimeSummaryService.ViewGauge> viewGauges =
                new EnumMap<>(RuntimeMetricKey.class);
        viewGauges.put(RuntimeMetricKey.PENDING_CONFIRM_COUNT, view -> {
            PendingMappingService.Page page = pendingMappings.page(view);
            if (!page.produced()) {
                return RuntimeSummaryService.GaugeResult.unavailable(page.emptyNote());
            }
            int pending = page.pendingCount();
            return pending == 0
                    ? RuntimeSummaryService.GaugeResult.ok("0 条", "视图「" + view + "」本批已全部确认")
                    : RuntimeSummaryService.GaugeResult.ok(pending + " 条",
                            "视图「" + view + "」本批还等着统计员点确认");
        });

        return new RuntimeSummaryService(metrics, gauges, viewGauges, clock);
    }
}