package com.hospital.metricdict.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberStatus;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.AliasTable;
import com.hospital.metricdict.mapping.DeterministicMatcher;
import com.hospital.metricdict.mapping.ExportColumn;
import com.hospital.metricdict.mapping.ModelFallbackMapper;
import com.hospital.metricdict.mapping.SampleNormalizer;
import com.hospital.metricdict.ops.InMemoryMetrics;
import com.hospital.metricdict.prompt.PromptIdentity;
import com.hospital.metricdict.prompt.PromptTemplate;
import com.hospital.metricdict.prompt.PromptTemplateDiff;
import com.hospital.metricdict.prompt.PromptTemplateRef;
import com.hospital.metricdict.prompt.PromptTemplateRegistry;
import com.hospital.metricdict.prompt.PromptTemplateRepository;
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
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 提示版本 + 调用链审计验收。对应复核人真正会问的两句话：
 *
 * <blockquote>
 *   <b>「这一列当时到底是用哪一版提示、哪个模型跑出来的？」</b>
 *   <b>「这两批映射结论不一致，是不是提示词改了？」</b>
 * </blockquote>
 *
 * <p>断言线共五组：
 *
 * <ol>
 *   <li><b>按映射 id 回放</b>——同一列（视图#序号#列名）历次调用按时间排开，
 *       模板版本、模型名、耗时、降级标志四列都在；</li>
 *   <li><b>按口径编码回放</b>——医保办问「这个口径被哪几列判过去」也能回放；</li>
 *   <li><b>提示改版后指纹变化 + 差异视图可查</b>——改一句话，
 *       版本号 +1、指纹变，且 diff 能定位到改的那几行；</li>
 *   <li><b>审计表全文检索不到提示明文</b>——不是逐字段查，是<b>把整表所有列拼成一段文本</b>
 *       再全文搜，任一列漏出去都算失败；</li>
 *   <li><b>查不到就明说查不到</b>——空回放报 REPLAY_NOT_FOUND，不给空列表。</li>
 * </ol>
 *
 * <p><b>边界声明</b>：本用例<b>不连任何真实模型端点</b>，也不连任何真实院内库。
 * 模板版本表 / 调用链回放 / 指纹 / 差异视图 / 明文反查都是<b>真实实现</b>；
 * {@code HttpServer} 与 {@code jdbc:h2:mem:} 属于测试数据层，
 * 换地址换库即可对接院内真实端点与真实字典库，协议面与字段面不变。
 */
class PromptVersionAuditTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String API_KEY = "test-key-<EXAMPLE>";
    private static final String MODEL = "院内自建小模型";
    private static final String MODEL_2 = "院内自建大模型";
    private static final String VIEW = "v_fee_detail_sample";
    private static final String BATCH = "<示例批次A>";
    private static final String CALIBER_CODE = "MT-IN-COST-002";
    private static final String TPL = PromptTemplateRegistry.FIELD_RANKING_SYSTEM;

    /**
     * v1 正文。刻意写成一句一眼能认出来的话——后面「全文搜不到明文」要搜的就是它。
     * 如果这句能出现在审计表的任何一列里，说明审计在偷偷存提示正文。
     */
    private static final String V1_BODY = """
            你是医院统计口径字典的字段挂载辅助。你只能对给定候选口径做语义排序与理由说明。
            硬约束：只允许使用候选集合中给出的 caliber_code，禁止发明候选集之外的口径。
            1. 不做诊断、不给治疗建议、不决定任何口径生效。
            2. 只输出 JSON 对象，不要输出解释性文字。
            """;

    /** v2 只动了两处：加一条「样例形态不得外推」，并把输出格式写死。 */
    private static final String V2_BODY = """
            你是医院统计口径字典的字段挂载辅助。你只能对给定候选口径做语义排序与理由说明。
            硬约束：只允许使用候选集合中给出的 caliber_code，禁止发明候选集之外的口径。
            0. 样例值只可用于判断数值形态，不得据此外推业务含义。
            1. 不做诊断、不给治疗建议、不决定任何口径生效。
            2. 只输出 JSON 对象，不要输出解释性文字或代码块围栏。
            """;

    private HttpServer server;
    private String baseUrl;

    private volatile int respondStatus = 200;
    private volatile String respondBody = "";
    private volatile long respondDelayMs = 0;

    private JdbcDataSource ds;
    private ModelCallAuditRepository auditRepo;
    private PromptTemplateRegistry registry;
    private ModelCallReplayService replay;
    private InMemoryMetrics metrics;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:promptver-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        auditRepo = new ModelCallAuditRepository(ds);
        auditRepo.initSchema();
        PromptTemplateRepository tplRepo = new PromptTemplateRepository(ds);
        tplRepo.initSchema();
        registry = new PromptTemplateRegistry(tplRepo);
        registry.register(TPL, V1_BODY);
        replay = new ModelCallReplayService(auditRepo, registry);
        metrics = new InMemoryMetrics();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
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

    private ModelGateway gateway(String model, Duration timeout) {
        return new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig(baseUrl, API_KEY, model, timeout),
                java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
                registry);
    }

    private ModelFallbackMapper mapper(ModelGateway g) {
        return new ModelFallbackMapper(new DeterministicMatcher(new AliasTable()), g, auditRepo, metrics);
    }

    // ------------------------------------------------------- 一、同一映射可回放

    @Test
    @DisplayName("按映射 id 回放：同一列的历次调用带模板版本、模型名、耗时与降级标志")
    void replayByMappingIdCarriesTemplateAndModel() {
        respondBody = okBody();
        ExportColumn col = column(1, "住院次均费用(元)");

        // 第一次：正常调用，模型 A
        mapper(gateway(MODEL, Duration.ofSeconds(5))).map(col, sampleCalibers());

        // 第二次：同列、同提示版本，换模型 B（院内扩容后并行挂了两个端点）
        mapper(gateway(MODEL_2, Duration.ofSeconds(5))).map(col, sampleCalibers());

        // 第三次：同列超时降级（超时窗必须短于替身延迟，否则压根不会超时）
        respondDelayMs = 900;
        mapper(gateway(MODEL, Duration.ofMillis(150))).map(col, sampleCalibers());

        ModelCallReplay chain = replay.byMappingId(col.triple());
        assertEquals(3, chain.size(), "三次尝试都得在链上，降级那次也不能少：" + chain.render());
        assertEquals(1, chain.degradedCount());
        assertEquals(List.of(MODEL, MODEL_2), List.copyOf(chain.models()),
                "两个端点都得能被读出来，否则「是不是换模型导致结论变了」没法查");
        assertEquals(List.of(TPL + " v1"), templateVersionKeys(chain),
                "本用例还没改版，三次都应指向 v1；且版本摘要必须带着指纹一起出现");
        assertEquals(1, chain.latestTemplate().version());

        ModelCallReplay.Step first = chain.steps().get(0);
        assertFalse(first.degraded());
        assertEquals(MODEL, first.model());
        assertEquals(CALIBER_CODE, first.caliberCode());
        assertEquals(40, first.promptDigest().length(), "每一步都要带提示指纹，否则无从复现当时发了什么");
        assertTrue(first.latencyMs() >= 0);

        ModelCallReplay.Step last = chain.steps().get(2);
        assertTrue(last.degraded());
        assertEquals(ModelFailureKind.TIMEOUT, last.failure());
        assertEquals(1, last.template().version(),
                "降级那次请求没发出去，指纹是空占位，但模板版本号必须还在——"
                        + "排障时正是靠它排除「不是提示改版」");

        assertTrue(chain.render().contains("模型=" + MODEL_2), "回放视图要能一眼看出换过模型");
    }

    @Test
    @DisplayName("按口径编码回放：医保办问「这个口径被哪几列判过去」也能回放")
    void replayByCaliberCode() {
        respondBody = okBody();
        mapper(gateway(MODEL, Duration.ofSeconds(5)))
                .map(column(1, "住院次均费用(元)"), sampleCalibers());
        mapper(gateway(MODEL, Duration.ofSeconds(5)))
                .map(column(2, "住院次均费用(元,含药费)"), sampleCalibers());

        ModelCallReplay chain = replay.byCaliberCode(CALIBER_CODE);
        assertEquals(2, chain.size(), "两列都判到同一口径，两条链都得能按口径捞出来");
        assertEquals(2, chain.steps().stream().map(ModelCallReplay.Step::mappingId).distinct().count(),
                "按口径回放要能看清是两条不同的列各自调过模型");

        DictionaryException missing = assertThrows(DictionaryException.class,
                () -> replay.byCaliberCode("MT-NOT-EXIST-999"));
        assertEquals(DictionaryErrorCode.REPLAY_NOT_FOUND, missing.errorCode());
        assertTrue(missing.getMessage().contains("无可回放"));
    }

    @Test
    @DisplayName("按提示模板版本回放：改完一版提示，能捞出这一版上线后跑挂过多少次")
    void replayByTemplateVersion() {
        respondBody = okBody();
        ExportColumn col = column(1, "住院次均费用(元)");
        mapper(gateway(MODEL, Duration.ofSeconds(5))).map(col, sampleCalibers());
        registry.revise(TPL, V2_BODY);
        mapper(gateway(MODEL, Duration.ofSeconds(5))).map(col, sampleCalibers());

        ModelCallReplay v1 = replay.byTemplate(TPL, 1);
        assertEquals(1, v1.size(), "v1 只跑过第一次，多出来的都算串版");
        assertEquals(List.of(TPL + " v1"), templateVersionKeys(v1));

        ModelCallReplay v2 = replay.byTemplate(TPL, 2);
        assertEquals(1, v2.size());
        assertEquals(2, v2.latestTemplate().version());

        DictionaryException bad = assertThrows(DictionaryException.class,
                () -> replay.byTemplate(TPL, 9));
        assertEquals(DictionaryErrorCode.REPLAY_NOT_FOUND, bad.errorCode());
    }

    @Test
    @DisplayName("查不到就明说查不到：空回放报 REPLAY_NOT_FOUND，不给空列表")
    void unknownMappingReportsNotFound() {
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> replay.byMappingId(VIEW + "#9#从未跑过的列"));
        assertEquals(DictionaryErrorCode.REPLAY_NOT_FOUND, e.errorCode(),
                "空列表在界面上长得和「查错了键」一样，审计工具最容易出的就是这个错");

        DictionaryException blank = assertThrows(DictionaryException.class,
                () -> replay.byMappingId("  "));
        assertEquals(DictionaryErrorCode.MISSING_FIELD, blank.errorCode());
    }

    // ------------------------------------------------------- 二、改版 → 指纹变 → 可 diff

    @Test
    @DisplayName("提示改版后指纹变化，历史审计行仍指向旧版不会被追认成新版")
    void revisionChangesFingerprintAndKeepsHistoryHonest() {
        respondBody = okBody();
        ExportColumn col = column(1, "住院次均费用(元)");
        mapper(gateway(MODEL, Duration.ofSeconds(5))).map(col, sampleCalibers());

        PromptTemplateRef v1 = registry.currentRef(TPL);
        assertEquals(1, v1.version());

        // 改版：加一条约束，生成 v2
        PromptTemplate v2 = registry.revise(TPL, V2_BODY);
        assertEquals(2, v2.version());
        assertNotEquals(v1.fingerprint(), v2.fingerprint(),
                "正文变了指纹必须变，否则两版提示在审计里长得一模一样");

        mapper(gateway(MODEL, Duration.ofSeconds(5))).map(col, sampleCalibers());

        ModelCallReplay chain = replay.byMappingId(col.triple());
        assertEquals(List.of(TPL + " v1", TPL + " v2"), templateVersionKeys(chain),
                "链上两版都要看得见，且按调用先后排列");
        assertEquals(2, chain.latestTemplate().version());

        String drift = replay.explainTemplateDrift(chain);
        assertTrue(drift.contains("v1"), drift);
        assertTrue(drift.contains("v2"), drift);
        assertTrue(drift.contains("样例值只可用于判断数值形态"),
                "差异视图里必须能读到改了那一句：" + drift);

        // 旧行不会被追认：v1 那一步的指纹仍指向 v1 的模板正文
        ModelCallReplay.Step oldStep = chain.steps().get(0);
        assertEquals(1, oldStep.template().version());
        assertEquals(v1.fingerprint(), oldStep.template().fingerprint());
    }

    @Test
    @DisplayName("版本差异视图：逐行定位改动，且库外改过的模板拒绝出差异")
    void diffViewLocatesChangedLines() {
        registry.revise(TPL, V2_BODY);

        PromptTemplateDiff diff = registry.diff(TPL, 1, 2);
        assertEquals(TPL, diff.templateId());
        assertEquals(1, diff.fromVersion());
        assertEquals(2, diff.toVersion());
        assertTrue(diff.changed(), "v1 与 v2 正文不同，必须判为有差异");
        assertFalse(diff.identical());
        assertEquals(2L, diff.changedLineCount(), "v2 只新增一行、末尾多四个字，差异应精确到行");

        String rendered = diff.render();
        assertTrue(rendered.contains("增"), rendered);
        assertTrue(rendered.contains("样例值只可用于判断数值形态"), rendered);
        assertTrue(rendered.contains("代码块围栏"), "末尾那句改动也得在差异视图里：" + rendered);

        // 同版对同版：无差异
        assertTrue(registry.diff(TPL, 2, 2).identical());

        // 库里没有的版本：报错，不拿当前版顶替
        assertEquals(DictionaryErrorCode.PROMPT_TEMPLATE_VERSION_NOT_FOUND,
                assertThrows(DictionaryException.class, () -> registry.diff(TPL, 1, 9)).errorCode());
    }

    @Test
    @DisplayName("正文未变的改版请求被拒：版本号不许空涨")
    void identicalRevisionIsRejected() {
        DictionaryException e = assertThrows(DictionaryException.class,
                () -> registry.revise(TPL, V1_BODY));
        assertEquals(DictionaryErrorCode.INVALID_FIELD, e.errorCode());
        assertEquals(1, registry.currentRef(TPL).version(), "被拒的改版不该推进版本号");
        assertEquals(1, registry.versions(TPL).size(), "被拒的改版也不该在版本表里留下空版本");
    }

    @Test
    @DisplayName("未接模板表的网关也给得出模板指针：版本号 1 起算，不至于查不出版本")
    void gatewayWithoutRegistryStillReportsTemplateRef() {
        ModelGateway bare = new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig(baseUrl, API_KEY, MODEL, Duration.ofSeconds(5)));
        PromptTemplateRef ref = bare.promptTemplateRef();
        assertEquals(TPL, ref.templateId());
        assertEquals(1, ref.version(), "未接模板表时由内置常量兜底起 v1，不至于查不出版本");
        assertEquals(40, ref.fingerprint().length());

        PromptIdentity identity = bare.promptIdentity(null);
        assertEquals(1, identity.template().version());
        assertEquals(ModelCallAudit.EMPTY_DIGEST, identity.promptDigest(),
                "请求为空时拼不出提示指纹，留空占位而不是编一个");
    }

    // ------------------------------------------------------- 三、审计表不得存提示明文

    @Test
    @DisplayName("审计表全文检索不到原始提示明文：整表所有列拼起来再搜")
    void auditTableContainsNoPromptPlaintext() throws Exception {
        respondBody = okBody();
        ExportColumn col = column(1, "住院次均费用(元)");
        mapper(gateway(MODEL, Duration.ofSeconds(5))).map(col, sampleCalibers());
        String v1Fingerprint = registry.currentRef(TPL).fingerprint();
        registry.revise(TPL, V2_BODY);
        String v2Fingerprint = registry.currentRef(TPL).fingerprint();
        respondStatus = 500;
        mapper(gateway(MODEL, Duration.ofSeconds(5))).map(col, sampleCalibers());   // 降级行也一并入库

        String wholeTable = dumpAuditTable();
        assertFalse(wholeTable.isBlank(), "审计表得真写进去了，否则这条断言是空的");
        assertTrue(wholeTable.contains(v1Fingerprint) && wholeTable.contains(v2Fingerprint),
                "指纹是允许入库的，模板指针就是靠它对得上版本");

        // 提示正文的任何片段都不得出现。逐句搜，不是只搜第一行。
        for (String fragment : new String[]{V1_BODY, V2_BODY,
                "你是医院统计口径字典的字段挂载辅助",
                "禁止发明候选集之外的口径",
                "样例值只可用于判断数值形态"}) {
            assertFalse(wholeTable.contains(fragment),
                    "审计表里出现了提示正文片段：" + fragment);
        }
        // 逐行搜，防止「只漏了一句」的漏网
        for (String line : (V1_BODY + "\n" + V2_BODY).lines().filter(l -> !l.isBlank()).toList()) {
            assertFalse(wholeTable.contains(line.strip()), "审计表里出现了提示正文整行：" + line);
        }
        // 样例值与凭据同样不留
        for (String sample : col.sampleValues()) {
            assertFalse(wholeTable.contains(sample), "审计表里出现了样例明文：" + sample);
        }
        assertFalse(wholeTable.contains(API_KEY), "审计表里出现了凭据明文");

        // 行对象的自检闸门也要过
        for (ModelCallAudit row : auditRepo.listByMappingId(col.triple())) {
            List<String> secrets = new ArrayList<>(col.sampleValues());
            secrets.add("你是医院统计口径字典的字段挂载辅助");
            secrets.add(API_KEY);
            row.assertNoPlaintext(secrets);
        }
    }

    /**
     * 把 {@code model_call_audit} 表所有行、所有列拼成一段文本。
     * 用 {@code SELECT *} 而不是写死列名——写死列名就等于假设「我知道该防哪几列」，
     * 而这个假设本身正是要防的东西。
     */
    private String dumpAuditTable() throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM model_call_audit")) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                for (int i = 1; i <= cols; i++) {
                    Object v = rs.getObject(i);
                    if (v != null) {
                        sb.append(v).append('');
                    }
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    @Test
    @DisplayName("自检闸门本身有效：审计行里塞了明文，assertNoPlaintext 必须当场报出来")
    void plaintextGuardActuallyBites() {
        ModelCallAudit clean = new ModelCallAudit(1L, "test", MODEL,
                VIEW, 1, "住院次均费用(元)", Instant.now(), 3L, 2, 100,
                ModelCallAudit.EMPTY_DIGEST, ModelCallAudit.EMPTY_DIGEST,
                false, null, "",
                new ModelCallTrace("m", CALIBER_CODE, PromptIdentity.none()));
        clean.assertNoPlaintext(List.of("绝不该出现的密语"));   // 干净的行不该报错

        // 漏洞一：样例明文被塞进失败详情
        ModelCallAudit leakyDetail = new ModelCallAudit(1L, "test", MODEL,
                VIEW, 1, "住院次均费用(元)", Instant.now(), 3L, 2, 100,
                ModelCallAudit.EMPTY_DIGEST, ModelCallAudit.EMPTY_DIGEST,
                false, null, "重试时带上了 9800.00",
                new ModelCallTrace("m", CALIBER_CODE, PromptIdentity.none()));
        DictionaryException e1 = assertThrows(DictionaryException.class,
                () -> leakyDetail.assertNoPlaintext(List.of("9800.00")));
        assertEquals(DictionaryErrorCode.INVALID_FIELD, e1.errorCode(),
                "守卫必须真的会咬人，否则它只是装饰");

        // 漏洞二：样例明文被塞进调用链的映射 id（不在摘要列，全靠这道闸拦）
        ModelCallAudit leakyTrace = new ModelCallAudit(1L, "test", MODEL,
                VIEW, 1, "住院次均费用(元)", Instant.now(), 3L, 2, 100,
                ModelCallAudit.EMPTY_DIGEST, ModelCallAudit.EMPTY_DIGEST,
                false, null, "",
                new ModelCallTrace(VIEW + "#1#9800.00", CALIBER_CODE, PromptIdentity.none()));
        DictionaryException e2 = assertThrows(DictionaryException.class,
                () -> leakyTrace.assertNoPlaintext(List.of("9800.00")));
        assertTrue(e2.getMessage().contains("拒绝落库"), e2.getMessage());
    }

    // ------------------------------------------------------- fixtures

    /**
     * 从回放链上抽出「模板 id + 版本号」，按首次出现顺序去重。
     * 版本摘要本身还带 8 位指纹前缀（{@code "id v1/xxxxxxxx"}），逐字比对会把
     * 断言绑死在指纹格式上，所以这里只取到版本号，格式另由指纹用例保证。
     */
    private static List<String> templateVersionKeys(ModelCallReplay chain) {
        List<String> keys = new ArrayList<>();
        for (ModelCallReplay.Step s : chain.steps()) {
            PromptTemplateRef t = s.template();
            String key = TPL + " v" + t.version();
            if (!keys.contains(key)) {
                keys.add(key);
            }
            if (t.present()) {
                assertTrue(t.summary().startsWith(key + "/"),
                        "版本摘要必须带指纹：" + t.summary());
            }
        }
        return keys;
    }

    private static ExportColumn column(int ordinal, String name) {
        List<String> samples = List.of("9800.00", "10250.00");
        return new ExportColumn(VIEW, ordinal, name, samples,
                SampleNormalizer.fingerprint(samples), BATCH, Instant.now());
    }

    private static List<Caliber> sampleCalibers() {
        List<Caliber> list = new ArrayList<>();
        list.add(caliber(CALIBER_CODE, "住院次均费用"));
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

    private static String okBody() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", "chatcmpl-local-stub");
        root.put("object", "chat.completion");
        ObjectNode choice = root.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putObject("message").put("role", "assistant").put("content",
                "{\"ranked\":[{\"caliber_code\":\"" + CALIBER_CODE + "\",\"caliber_name\":\"住院次均费用\","
                        + "\"confidence\":0.95,\"reason\":\"列名与口径名一致且单位同为元\"}],"
                        + "\"explanation\":\"该列是住院侧的费用汇总口径\"}");
        choice.put("finish_reason", "stop");
        return root.toString();
    }
}