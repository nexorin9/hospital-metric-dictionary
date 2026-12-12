package com.hospital.metricdict.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberAuditRepository;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.caliber.CaliberWorkflowService;
import com.hospital.metricdict.caliber.TransitionInitiator;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.DeterministicMatcher;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.MappingDraft;
import com.hospital.metricdict.mapping.ModelFallbackMapper;
import com.hospital.metricdict.ops.InMemoryMetrics;
import com.hospital.metricdict.ops.Metrics;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型不可达降级验收。四条断言线，对应现场四种「模型用不了」：
 *
 * <ol>
 *   <li><b>超时</b>——内网模型端点常见，网关慢一拍就够呛；</li>
 *   <li><b>连接失败</b>——端点进程没起或端口不通；</li>
 *   <li><b>服务端报错</b>——5xx，网关自己炸了；</li>
 *   <li><b>返回体不合规</b>——200 但 JSON 结构对不上 schema。</li>
 * </ol>
 *
 * <p>四类都要落到同一件事上：<b>草稿仍出得来，但标 needs-review</b>；
 * 且无论哪一类，<b>都不许把口径状态往前推一步</b>。
 *
 * <p><b>边界声明</b>：本用例<b>不连任何真实模型端点</b>，也不连任何真实院内库。
 * 降级判定、审计落库、脱敏校验、状态机拒绝都是<b>真实实现</b>；
 * {@code HttpServer} 与 {@code jdbc:h2:mem:} 属于测试数据层，
 * 换地址换库即可对接院内真实端点，协议面与字段面不变。
 */
class ModelFallbackTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String API_KEY = "test-key-<EXAMPLE>";
    private static final String MODEL = "院内自建小模型";
    private static final String VIEW = "v_fee_detail_sample";
    private static final String BATCH = "<示例批次A>";

    private HttpServer server;
    private String baseUrl;

    private volatile int respondStatus = 200;
    private volatile String respondBody = "";
    private volatile long respondDelayMs = 0;
    private final AtomicInteger requestCount = new AtomicInteger();

    private JdbcDataSource ds;
    private ModelCallAuditRepository auditRepo;
    private CaliberRepository caliberRepo;
    private CaliberWorkflowService workflow;
    private InMemoryMetrics metrics;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:fallback-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        auditRepo = new ModelCallAuditRepository(ds);
        auditRepo.initSchema();
        caliberRepo = new CaliberRepository(ds);
        caliberRepo.initSchema();
        CaliberAuditRepository caliberAudits = new CaliberAuditRepository(ds);
        caliberAudits.initSchema();
        workflow = new CaliberWorkflowService(caliberRepo, caliberAudits);
        metrics = new InMemoryMetrics();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        requestCount.incrementAndGet();
        try (InputStream in = exchange.getRequestBody()) {
            in.readAllBytes();
        }
        if (respondDelayMs > 0) {
            try {
                Thread.sleep(respondDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] out = respondBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(respondStatus, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    private ModelGateway gateway(Duration timeout) {
        return new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig(baseUrl, API_KEY, MODEL, timeout));
    }

    private ModelFallbackMapper mapper(ModelGateway gateway) {
        return new ModelFallbackMapper(new DeterministicMatcher(new com.hospital.metricdict.mapping.AliasTable()),
                gateway, auditRepo, metrics);
    }

    // ------------------------------------------------------------ 四类降级

    @Test
    @DisplayName("超时：草稿仍出得来并标 needs-review，审计落一条降级行")
    void timeoutDegradesToDeterministicDraft() {
        respondDelayMs = 600;
        respondBody = okBody();

        MappingDraft draft = mapper(gateway(Duration.ofMillis(120)))
                .map(column(1, "住院次均费用(元)"), sampleCalibers());

        assertTrue(draft.needsReview(), "超时后草稿必须标 needs-review");
        assertEquals(ModelFailureKind.TIMEOUT, draft.degradedFrom());
        assertNotNull(draft.best(), "超时丢的是排序精度不是可用性：确定性建议必须在");
        assertEquals(CaliberStatus.PENDING_CONFIRM, draft.proposalStatus());
        assertTrue(draft.summary().contains("超时"), "复核行须写明是超时：" + draft.summary());

        List<ModelCallAudit> degraded = auditRepo.listDegraded();
        assertEquals(1, degraded.size(), "超时这次尝试必须留痕，哪怕它压根没拿到结果");
        ModelCallAudit row = degraded.get(0);
        assertEquals(ModelFailureKind.TIMEOUT, row.failure());
        assertTrue(row.degraded());
        assertTrue(row.latencyMs() >= 0);
        assertEquals(ModelCallAudit.EMPTY_DIGEST, row.outputDigest(),
                "没有出参就不能伪造出参指纹");
        assertEquals(1L, metrics.snapshot().modelCalls());
        assertEquals(1L, metrics.snapshot().degradedModelCalls());
    }

    @Test
    @DisplayName("连接失败：端点不通时落确定性路径，不把网络问题抛给临床岗")
    void connectionFailureDegrades() throws IOException {
        String deadUrl;
        try (ServerSocket hole = new ServerSocket(0)) {
            deadUrl = "http://127.0.0.1:" + hole.getLocalPort();
        }
        ModelGateway dead = new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig(deadUrl, API_KEY, MODEL, Duration.ofSeconds(2)));

        MappingDraft draft = mapper(dead).map(column(1, "住院次均费用(元)"), sampleCalibers());

        assertTrue(draft.needsReview());
        assertEquals(ModelFailureKind.CONNECTION_REFUSED, draft.degradedFrom());
        assertEquals(1, auditRepo.countDegraded());
        assertEquals(0, requestCount.get(), "本用例的协议替身不该收到任何请求");
    }

    @Test
    @DisplayName("服务端报错：5xx 同样降级，不改任何状态")
    void serverErrorDegrades() {
        respondStatus = 500;
        respondBody = "{\"error\":\"upstream busy\"}";

        MappingDraft draft = mapper(gateway(Duration.ofSeconds(5)))
                .map(column(1, "住院次均费用(元)"), sampleCalibers());

        assertTrue(draft.needsReview());
        assertEquals(ModelFailureKind.SERVER_ERROR, draft.degradedFrom());
        assertEquals(CaliberStatus.PENDING_CONFIRM, draft.proposalStatus());
    }

    @Test
    @DisplayName("返回体不合规：200 但结构对不上 schema，按校验失败降级而不是放行")
    void schemaInvalidDegrades() {
        respondStatus = 200;
        respondBody = chatCompletion("{\"ranked\":\"这不是数组\",\"explanation\":42}");

        MappingDraft draft = mapper(gateway(Duration.ofSeconds(5)))
                .map(column(1, "住院次均费用(元)"), sampleCalibers());

        assertTrue(draft.needsReview());
        assertEquals(ModelFailureKind.SCHEMA_INVALID, draft.degradedFrom());
    }

    @Test
    @DisplayName("未配置端点：请求一个都不发，但仍留痕并标 needs-review")
    void unconfiguredDegradesWithoutOutboundCall() {
        ModelGateway none = new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig("", "", MODEL, Duration.ofSeconds(3)));

        MappingDraft draft = mapper(none).map(column(1, "住院次均费用(元)"), sampleCalibers());

        assertTrue(draft.needsReview());
        assertEquals(ModelFailureKind.NOT_CONFIGURED, draft.degradedFrom());
        assertEquals(0, requestCount.get(), "未配置端点时一个请求都不该发出去");
        assertEquals(1, auditRepo.countDegraded(), "没发出去的尝试也要留痕：它就是「模型没配」的证据");
    }

    // ------------------------------------------------------------ 状态绝不自己往前走

    @Test
    @DisplayName("降级路径不写回、不改任何状态：模型输出推进发布被状态机当场拒掉")
    void degradedPathNeverAdvancesState() {
        List<Caliber> calibers = sampleCalibers();
        caliberRepo.saveAll(calibers);
        long publishedBefore = caliberRepo.findByStatus(CaliberStatus.PUBLISHED).size();

        respondStatus = 500;
        respondBody = "{\"error\":\"upstream busy\"}";
        MappingDraft draft = mapper(gateway(Duration.ofSeconds(5)))
                .map(column(1, "住院次均费用(元)"), calibers);

        // 1) 草稿给出的状态恒为 待确认
        assertEquals(CaliberStatus.PENDING_CONFIRM, draft.proposalStatus());

        // 2) 借降级草稿的口径试着推进到 已发布：必须被拒
        String code = draft.caliberCode();
        assertFalse(code.isBlank(), "降级草稿仍应给出确定性建议口径，便于人工核对");
        DictionaryException rejected = assertThrows(DictionaryException.class,
                () -> workflow.setStatus(code, 1, CaliberStatus.PUBLISHED,
                        TransitionInitiator.MODEL_OUTPUT, "<模型草稿>", "提示摘要指纹", "digest-only"));
        assertEquals("NON_HUMAN_TRANSITION_REJECTED", rejected.code());

        // 3) 口径状态一条没动
        assertEquals(publishedBefore, caliberRepo.findByStatus(CaliberStatus.PUBLISHED).size(),
                "降级路径不得改任何口径状态");
        assertEquals(CaliberStatus.PUBLISHED, caliberRepo.findVersion(code, 1).orElseThrow().status());
    }

    // ------------------------------------------------------------ 审计元数据

    @Test
    @DisplayName("审计元数据只留摘要：模型名、耗时、入参/出参指纹、降级标志，不含样例明文与凭据")
    void auditKeepsDigestOnly() {
        respondBody = okBody();
        ExportColumn col = column(1, "住院次均费用(元)");

        MappingDraft draft = mapper(gateway(Duration.ofSeconds(5))).map(col, sampleCalibers());
        assertFalse(draft.needsReview(), "成功路径不该标 needs-review：" + draft.summary()
                + " degradedFrom=" + draft.degradedFrom());

        List<ModelCallAudit> rows = auditRepo.listByView(VIEW);
        assertEquals(1, rows.size());
        ModelCallAudit row = rows.get(0);
        assertFalse(row.degraded());
        assertEquals(MODEL, row.model());
        assertEquals(40, row.inputDigest().length(), "入参只留 SHA-1 指纹");
        assertEquals(40, row.outputDigest().length(), "出参只留 SHA-1 指纹");
        assertTrue(row.candidateCount() > 0);
        assertEquals(col.colName(), row.colName());
        assertEquals(0L, auditRepo.countDegraded(), "成功路径不该混进降级统计");

        // 逐字段反查：样例值与凭据都不得出现在审计任何一列
        String all = row.allText();
        for (String sample : col.sampleValues()) {
            assertFalse(all.contains(sample), "审计里出现了样例明文：" + sample);
        }
        assertFalse(all.contains(API_KEY), "审计里出现了凭据明文");
        assertFalse(row.summary().contains(API_KEY));
        assertFalse(row.summary().contains("9800.00"));
    }

    @Test
    @DisplayName("降级审计同样只留摘要：失败原因可读，明文一律不留")
    void degradedAuditKeepsDigestOnly() {
        respondDelayMs = 600;
        respondBody = okBody();
        ExportColumn col = column(1, "住院次均费用(元)");

        mapper(gateway(Duration.ofMillis(120))).map(col, sampleCalibers());

        ModelCallAudit row = auditRepo.listDegraded().get(0);
        assertTrue(row.allText().contains(ModelFailureKind.TIMEOUT.zh()) || row.failureDetail().length() > 0,
                "降级原因要能读出来，信息科才知道该去查网络还是查凭据");
        String all = row.allText();
        for (String sample : col.sampleValues()) {
            assertFalse(all.contains(sample), "降级审计里出现了样例明文：" + sample);
        }
        assertFalse(all.contains(API_KEY));
    }

    // ------------------------------------------------------------ 指标

    @Test
    @DisplayName("运行指标可读回：展开耗时、映射命中率、待确认数、术语服务可达性")
    void metricsAreReadable() {
        metrics.recordExpandLatency(120);
        metrics.recordExpandLatency(180);
        metrics.recordMappingRun(10, 8);
        metrics.recordMappingRun(10, 9);
        metrics.setPendingConfirmCount(6);
        metrics.setTerminologyReachable(true);

        Metrics.Snapshot s = metrics.snapshot();
        assertEquals(2L, s.expandRuns());
        assertEquals(150L, s.expandLatencyMsAvg());
        assertEquals(2L, s.mappingRuns());
        assertEquals(0.85, s.mappingHitRate(), 1e-9, "命中率按累计列数算，不是每次运行取平均");
        assertEquals(6L, s.pendingConfirmTotal());
        assertTrue(s.terminologyReachable());

        metrics.reset();
        assertEquals(Metrics.Snapshot.empty(), metrics.snapshot());
    }

    @Test
    @DisplayName("NOOP 指标不抛异常、读回全零：指标缺失不该把主流程拖垮")
    void noopMetricsIsSafe() {
        Metrics.NOOP.recordExpandLatency(50);
        Metrics.NOOP.recordMappingRun(5, 5);
        Metrics.NOOP.recordModelCall(VIEW, true);
        Metrics.NOOP.setTerminologyReachable(false);
        Metrics.NOOP.setPendingConfirmCount(3);
        assertEquals(Metrics.Snapshot.empty(), Metrics.NOOP.snapshot());

        // 装配时传 null 也回落到 NOOP，而不是 NPE
        ModelFallbackMapper bare = new ModelFallbackMapper(
                new DeterministicMatcher(new com.hospital.metricdict.mapping.AliasTable()), null, null, null);
        MappingDraft draft = bare.map(column(1, "住院次均费用(元)"), sampleCalibers());
        assertTrue(draft.needsReview());
        assertEquals(ModelFailureKind.NOT_CONFIGURED, draft.degradedFrom());
        assertEquals(Metrics.Snapshot.empty(), bare.metrics().snapshot());
    }

    // ------------------------------------------------------------ fixtures

    private static ExportColumn column(int ordinal, String name) {
        List<String> samples = List.of("9800.00", "10250.00");
        return new ExportColumn(VIEW, ordinal, name, samples,
                com.hospital.metricdict.mapping.SampleNormalizer.fingerprint(samples),
                BATCH, Instant.now());
    }

    private static List<Caliber> sampleCalibers() {
        List<Caliber> list = new ArrayList<>();
        list.add(caliber("MT-IN-COST-002", "住院次均费用"));
        list.add(caliber("MT-OUT-REVENUE-004", "门诊收入金额"));
        return list;
    }

    private static Caliber caliber(String code, String name) {
        return Caliber.builder()
                .caliberCode(code)
                .version(1)
                .caliberName(name)
                .parentCode(null)
                .caliberText(name + "统计口径，统计日期以业务发生当日为准")
                .effectiveFrom(LocalDate.of(2024, 1, 1))
                .effectiveTo(null)
                .prevVersion(null)
                .status(CaliberStatus.PUBLISHED)
                .declaredDownstream(List.of("<示例下游报表A>"))
                .updatedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .build();
    }

    /**
     * 合规的排序响应。只排候选集内确实有的口径编码——
     * 网关对「返回了候选集以外的口径」是按 SCHEMA_INVALID 拒收的，
     * 这条边界在 ModelGatewayProtocolTest 里已单独验过，这里不再复现。
     */
    private static String okBody() {
        return chatCompletion("{\"ranked\":["
                + "{\"caliber_code\":\"MT-IN-COST-002\",\"caliber_name\":\"住院次均费用\","
                + "\"confidence\":0.95,\"reason\":\"列名与口径名一致且单位同为元\"}"
                + "],\"explanation\":\"该列是住院侧的费用汇总口径\"}");
    }

    private static String chatCompletion(String assistantContent) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", "chatcmpl-local-stub");
        root.put("object", "chat.completion");
        ObjectNode choice = root.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putObject("message").put("role", "assistant").put("content", assistantContent);
        choice.put("finish_reason", "stop");
        return root.toString();
    }
}