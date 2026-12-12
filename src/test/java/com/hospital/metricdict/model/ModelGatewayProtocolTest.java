package com.hospital.metricdict.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.mapping.MatchPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型网关协议兼容性验收：对着一个本地协议替身发真的 HTTP 请求，
 * 逐条断言「请求体长什么样、凭据从哪来、返回坏了怎么办、断了怎么办」。
 *
 * <p><b>边界声明</b>：本用例<b>不连任何真实模型端点</b>。协议形状（OpenAI-compatible
 * chat completions）、请求体字段、schema 白名单校验、网络语义分类都是<b>真实实现</b>；
 * {@code HttpServer} 替身只负责按脚本回一个响应体，用来触发各类失败分支。
 * 替身不是最终对接方式——院内真正的模型端点由 {@code MODEL_BASE_URL} 指向，
 * 协议面完全一致，换的只是地址；凭据由 {@code MODEL_API_KEY} 注入，本用例里是假值。
 */
class ModelGatewayProtocolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 假凭据，仅用于断言 Authorization 头的形状，不对应任何真实账号。 */
    private static final String API_KEY = "test-key-<EXAMPLE>";
    private static final String MODEL = "院内自建小模型";

    private HttpServer server;
    private String baseUrl;

    /** 协议替身收到的最后一次请求，供断言。 */
    private volatile String capturedMethod;
    private volatile String capturedPath;
    private volatile String capturedAuth;
    private volatile String capturedBody;
    private final AtomicInteger requestCount = new AtomicInteger();

    /** 替身按脚本回什么；默认回一个合规排序。 */
    private volatile int respondStatus = 200;
    private volatile String respondBody = "";
    private volatile long respondDelayMs = 0;

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        requestCount.incrementAndGet();
        capturedMethod = exchange.getRequestMethod();
        capturedPath = exchange.getRequestURI().getPath();
        capturedAuth = exchange.getRequestHeaders().getFirst("Authorization");
        try (InputStream in = exchange.getRequestBody()) {
            capturedBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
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

    private OpenAiCompatibleModelGateway gateway(Duration timeout) {
        return new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig(baseUrl, API_KEY, MODEL, timeout));
    }

    // ------------------------------------------------------------ 配置面

    @Test
    @DisplayName("配置面：四个配置项全部来自环境变量，缺 MODEL_BASE_URL 即视为未配置")
    void configBindsFromEnvironment() {
        Map<String, String> env = new HashMap<>();
        env.put(ModelGatewayConfig.ENV_BASE_URL, baseUrl);
        env.put(ModelGatewayConfig.ENV_API_KEY, API_KEY);
        env.put(ModelGatewayConfig.ENV_MODEL, MODEL);
        env.put(ModelGatewayConfig.ENV_TIMEOUT, "9");

        ModelGatewayConfig cfg = ModelGatewayConfig.fromEnv(env);
        assertTrue(cfg.configured());
        assertEquals(MODEL, cfg.model());
        assertEquals(Duration.ofSeconds(9), cfg.timeout());
        assertTrue(cfg.sendsAuthorization());

        // 未配置端点：不得回落任何本地假模型，必须明说没配
        ModelGatewayConfig missing = ModelGatewayConfig.fromEnv(Map.of());
        assertFalse(missing.configured());
        ModelCallException ex = assertThrows(ModelCallException.class, missing::requireConfigured);
        assertEquals(ModelFailureKind.NOT_CONFIGURED, ex.failure());
        assertEquals("MODEL_NOT_CONFIGURED", ex.code());
        assertTrue(ex.getMessage().contains("MODEL_BASE_URL"),
                "报错须写明该配哪个变量：" + ex.getMessage());

        // 凭据明文不得出现在面向界面/日志的描述里
        assertFalse(cfg.toString().contains(API_KEY), "凭据不得出现在 toString：" + cfg);
        assertFalse(cfg.describe().contains(API_KEY), "凭据不得出现在 describe：" + cfg.describe());
    }

    @Test
    @DisplayName("未配置端点时 rank 直接报 MODEL_NOT_CONFIGURED，不发出任何请求也不回落本地假模型")
    void unconfiguredGatewayMakesNoRequest() {
        OpenAiCompatibleModelGateway gw = new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig("", "", MODEL, Duration.ofSeconds(3)));
        assertFalse(gw.configured());

        ModelCallException ex = assertThrows(ModelCallException.class,
                () -> gw.rank(sampleRequest()));
        assertEquals("MODEL_NOT_CONFIGURED", ex.code());
        assertEquals(0, requestCount.get(), "未配置时一个请求都不该发出去");
    }

    // ------------------------------------------------------------ 请求形状

    @Test
    @DisplayName("请求体是 OpenAI-compatible chat completion 结构，Authorization 头取自 MODEL_API_KEY")
    void requestFollowsChatCompletionProtocol() throws Exception {
        respondBody = okBody();
        ModelRanking ranking = gateway(Duration.ofSeconds(5)).rank(sampleRequest());

        assertEquals("POST", capturedMethod);
        assertEquals("/v1/chat/completions", capturedPath);
        assertEquals("Bearer " + API_KEY, capturedAuth, "凭据必须取自 MODEL_API_KEY");

        JsonNode root = MAPPER.readTree(capturedBody);
        assertEquals(MODEL, root.path("model").asText());
        assertEquals("json_object", root.path("response_format").path("type").asText());
        JsonNode messages = root.path("messages");
        assertTrue(messages.isArray() && messages.size() == 2, "应为 system + user 两条消息");
        assertEquals("system", messages.get(0).path("role").asText());
        assertEquals("user", messages.get(1).path("role").asText());

        // 用户消息里只能有列形态摘要与候选集，不得出现整表数据
        JsonNode payload = MAPPER.readTree(messages.get(1).path("content").asText());
        assertEquals("v_fee_detail_sample", payload.path("column").path("view_name").asText());
        assertEquals("住院次均费用(元)", payload.path("column").path("col_name").asText());
        assertEquals(2, payload.path("candidates").size());
        assertEquals("MT-IN-COST-002", payload.path("candidates").get(0).path("caliber_code").asText());
        assertFalse(capturedBody.contains("金额明细表"), "整表数据不得外发");

        assertNotNull(ranking);
        assertFalse(ranking.empty());
        assertEquals(MatchPath.MODEL, ranking.best().path());
    }

    @Test
    @DisplayName("空凭据时不发 Authorization 头，也不发空 Bearer（院内自建端点免认证）")
    void blankKeyOmitsAuthorizationHeader() {
        respondBody = okBody();
        OpenAiCompatibleModelGateway gw = new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig(baseUrl, "", MODEL, Duration.ofSeconds(5)));
        assertFalse(gw.config().sendsAuthorization());

        gw.rank(sampleRequest());

        assertNull(capturedAuth, "凭据为空时不得发出任何 Authorization 头");
        assertEquals(1, requestCount.get());
    }

    @Test
    @DisplayName("入参只带候选集内口径与脱敏列信息：候选集外口径根本发不出去")
    void requestNeverCarriesOutOfSetCalibers() {
        respondBody = okBody();
        List<CaliberBrief> candidates = List.of(
                new CaliberBrief("MT-IN-COST-002", "住院次均费用"),
                new CaliberBrief("MT-OUT-REVENUE-004", "门诊收入金额"));
        ModelRankingRequest req = new ModelRankingRequest(
                "v_fee_detail_sample", 1, "次均住院费用", List.of("9800.00", "10250.00"), candidates);

        gateway(Duration.ofSeconds(5)).rank(req);

        assertTrue(capturedBody.contains("MT-IN-COST-002"));
        assertTrue(capturedBody.contains("MT-OUT-REVENUE-004"));
        assertFalse(capturedBody.contains("MT-LEGACY-VISIT-009"), "候选集外的口径编码不得出现在请求体里");
        assertFalse(capturedBody.contains("门诊挂号人次"), "候选集外的口径名称不得出现在请求体里");
    }

    @Test
    @DisplayName("疑似患者可识别明细在构造请求对象时就被拦，根本到不了 HTTP 层")
    void identifiableSamplesAreRejectedBeforeHttp() {
        // 拦截点比「发请求前」更早：构造 ModelRankingRequest 时就拒，
        // 因此一个 ModelRankingRequest 都造不出来，更谈不上发出去。
        DictionaryException ex = assertThrows(DictionaryException.class,
                () -> new ModelRankingRequest(
                        "v_fee_detail_sample", 1, "患者联系方式",
                        List.of("13800138000"), List.of(new CaliberBrief("MT-X-001", "某口径"))));
        assertEquals("SAMPLE_NOT_DEIDENTIFIED", ex.code());

        // 反证：同形状但样例已脱敏的请求构造正常，且随后真的能发出去
        ModelRankingRequest clean = new ModelRankingRequest(
                "v_fee_detail_sample", 1, "患者联系方式",
                List.of("已脱敏A", "已脱敏B"), List.of(new CaliberBrief("MT-X-001", "某口径")));
        respondBody = chatCompletion(
                "{\"ranked\":[{\"caliber_code\":\"MT-X-001\",\"caliber_name\":\"某口径\","
                        + "\"confidence\":0.5,\"reason\":\"列名接近\"}]}");
        gateway(Duration.ofSeconds(5)).rank(clean);
        assertEquals(1, requestCount.get(), "脱敏后的请求应当正常发出");
    }

    // ------------------------------------------------------------ 响应校验

    @Test
    @DisplayName("助手消息内部 schema 不合法时抛 MODEL_SCHEMA_INVALID，绝不按首字段兜底取值")
    void invalidPayloadIsRejectedNotSalvaged() {
        List<String> brokenPayloads = List.of(
                // 缺 caliber_code
                "{\"ranked\":[{\"caliber_name\":\"住院次均费用\",\"confidence\":0.6,\"reason\":\"名称接近\"}]}",
                // confidence 不是数值
                "{\"ranked\":[{\"caliber_code\":\"MT-IN-COST-002\",\"confidence\":\"很高\",\"reason\":\"名称接近\"}]}",
                // confidence 越界
                "{\"ranked\":[{\"caliber_code\":\"MT-IN-COST-002\",\"confidence\":1.8,\"reason\":\"名称接近\"}]}",
                // 缺 reason：没有理由的候选不交给人工复核
                "{\"ranked\":[{\"caliber_code\":\"MT-IN-COST-002\",\"confidence\":0.6}]}",
                // 缺 caliber_name
                "{\"ranked\":[{\"caliber_code\":\"MT-IN-COST-002\",\"confidence\":0.6,\"reason\":\"名称接近\"}]}",
                // ranked 为空
                "{\"ranked\":[]}",
                // 整个 payload 缺 ranked
                "{\"explanation\":\"看不太出来\"}",
                // ranked 项不是对象
                "{\"ranked\":[\"住院次均费用\"]}");

        for (String payload : brokenPayloads) {
            respondBody = chatCompletion(payload);
            ModelCallException ex = assertThrows(ModelCallException.class,
                    () -> gateway(Duration.ofSeconds(5)).rank(sampleRequest()),
                    "该返回体应被判为结构不合法：" + payload);
            assertEquals("MODEL_SCHEMA_INVALID", ex.code(), "结构不合法应报 MODEL_SCHEMA_INVALID");
            assertEquals(ModelFailureKind.SCHEMA_INVALID, ex.failure());
        }
    }

    @Test
    @DisplayName("外壳本身就坏掉时（无 choices / content 非文本 / content 非 JSON / 整包非 JSON）同样拒收")
    void brokenEnvelopeIsRejected() {
        List<String> brokenEnvelopes = List.of(
                "{\"object\":\"chat.completion\"}",
                "{\"choices\":[]}",
                "{\"choices\":[{\"message\":{\"content\":\"我认为最像的是住院次均费用\"}}]}",
                "{\"choices\":[{\"message\":{\"role\":\"assistant\"}}]}",
                "这不是 JSON");

        for (String envelope : brokenEnvelopes) {
            respondBody = envelope;
            ModelCallException ex = assertThrows(ModelCallException.class,
                    () -> gateway(Duration.ofSeconds(5)).rank(sampleRequest()),
                    "该外壳应被判为结构不合法：" + envelope);
            assertEquals("MODEL_SCHEMA_INVALID", ex.code());
        }
    }

    @Test
    @DisplayName("候选集外口径一律拒收：模型不得自行发明字典里没有的口径")
    void caliberOutsideCandidateSetIsRejected() {
        respondBody = chatCompletion(
                "{\"ranked\":[{\"caliber_code\":\"MT-LAB-HGB-003\",\"caliber_name\":\"血清血红蛋白浓度\","
                        + "\"confidence\":0.9,\"reason\":\"都是数值\"}]}");

        ModelCallException ex = assertThrows(ModelCallException.class,
                () -> gateway(Duration.ofSeconds(5)).rank(sampleRequest()));
        assertEquals("MODEL_SCHEMA_INVALID", ex.code());
        assertTrue(ex.getMessage().contains("MT-LAB-HGB-003"),
                "报错须点名是哪条越界口径：" + ex.getMessage());
    }

    @Test
    @DisplayName("合规响应：解析出排序与理由，模型置信度封顶 0.70，永远盖不过确定性路径")
    void validResponseIsParsedAndCapped() {
        respondBody = okBody();
        ModelRanking ranking = gateway(Duration.ofSeconds(5)).rank(sampleRequest());

        assertEquals(2, ranking.ranked().size());
        assertEquals("MT-IN-COST-002", ranking.best().caliberCode());
        assertFalse(ranking.best().reason().isBlank(), "候选必须附一句人话理由供人工复核");
        assertFalse(ranking.explanation().isBlank());

        // 替身给的首名 confidence 是 0.99，解析后必须被压到封顶值
        assertEquals(ModelRanking.MODEL_CONFIDENCE_CAP, ranking.confidence(), 1e-9);
        assertTrue(ranking.confidence() < MatchPath.CONCEPT_MAP.baseConfidence(),
                "模型路径置信度不应盖过确定性路径");

        assertEquals("stop", ranking.meta().finishReason());
        assertEquals(2, ranking.meta().candidateCount());
        assertTrue(ranking.meta().latencyMs() >= 0);
        assertTrue(ranking.meta().authorizationSent());
        assertFalse(ranking.meta().summary().contains(API_KEY), "调用元数据不得含凭据明文");
    }

    @Test
    @DisplayName("模型分数乱序时按置信度重排，保证「排第一即最像」")
    void outOfOrderScoresAreSorted() {
        respondBody = chatCompletion(
                "{\"ranked\":["
                        + "{\"caliber_code\":\"MT-OUT-REVENUE-004\",\"caliber_name\":\"门诊收入金额\","
                        + "\"confidence\":0.30,\"reason\":\"弱相关\"},"
                        + "{\"caliber_code\":\"MT-IN-COST-002\",\"caliber_name\":\"住院次均费用\","
                        + "\"confidence\":0.62,\"reason\":\"名称与单位均接近\"}"
                        + "],\"explanation\":\"更像住院次均费用\"}");

        ModelRanking ranking = gateway(Duration.ofSeconds(5)).rank(sampleRequest());
        assertEquals("MT-IN-COST-002", ranking.best().caliberCode());
        assertEquals(0.62, ranking.confidence(), 1e-9);
    }

    @Test
    @DisplayName("自建端点把 JSON 包在代码块围栏里也能解析（形态兼容，不是结构兜底）")
    void fencedJsonIsAccepted() {
        StringBuilder fenced = new StringBuilder("```json\n{\"ranked\":[{\"caliber_code\":\"MT-IN-COST-002\",");
        fenced.append("\"caliber_name\":\"住院次均费用\",\"confidence\":0.6,\"reason\":\"名称接近\"}]}\n```");
        respondBody = chatCompletion(fenced.toString());

        ModelRanking ranking = gateway(Duration.ofSeconds(5)).rank(sampleRequest());
        assertEquals("MT-IN-COST-002", ranking.best().caliberCode());
    }

    // ------------------------------------------------------------ 网络语义

    @Test
    @DisplayName("4xx 与 5xx 各归各的错误码，不混成一句「模型不可用」")
    void clientAndServerErrorsAreSeparated() {
        respondStatus = 401;
        respondBody = "{\"error\":{\"message\":\"invalid api key\"}}";
        ModelCallException clientErr = assertThrows(ModelCallException.class,
                () -> gateway(Duration.ofSeconds(5)).rank(sampleRequest()));
        assertEquals(ModelFailureKind.CLIENT_ERROR, clientErr.failure());
        assertEquals("MODEL_CLIENT_ERROR", clientErr.code());
        assertTrue(clientErr.getMessage().contains("401"), "4xx 报错须带状态码：" + clientErr.getMessage());

        respondStatus = 503;
        respondBody = "{\"error\":{\"message\":\"upstream unavailable\"}}";
        ModelCallException serverErr = assertThrows(ModelCallException.class,
                () -> gateway(Duration.ofSeconds(5)).rank(sampleRequest()));
        assertEquals(ModelFailureKind.SERVER_ERROR, serverErr.failure());
        assertEquals("MODEL_SERVER_ERROR", serverErr.code());
        assertTrue(serverErr.getMessage().contains("503"), "5xx 报错须带状态码：" + serverErr.getMessage());
    }

    @Test
    @DisplayName("超时归 TIMEOUT、连接被拒归 CONNECTION_REFUSED，两者都不推进任何业务状态")
    void timeoutAndConnectionRefusedAreSeparated() throws IOException {
        respondDelayMs = 1200;
        respondBody = okBody();
        ModelCallException timeout = assertThrows(ModelCallException.class,
                () -> gateway(Duration.ofMillis(200)).rank(sampleRequest()));
        assertEquals(ModelFailureKind.TIMEOUT, timeout.failure());
        assertEquals("MODEL_TIMEOUT", timeout.code());

        // 指向一个确定没人监听的回环端口
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        OpenAiCompatibleModelGateway dead = new OpenAiCompatibleModelGateway(
                new ModelGatewayConfig("http://127.0.0.1:" + deadPort, API_KEY, MODEL, Duration.ofSeconds(2)));
        ModelCallException refused = assertThrows(ModelCallException.class,
                () -> dead.rank(sampleRequest()));
        assertEquals(ModelFailureKind.CONNECTION_REFUSED, refused.failure());
        assertEquals("MODEL_CONNECTION_FAILED", refused.code());
    }

    // ------------------------------------------------------------ 夹具

    private static ModelRankingRequest sampleRequest() {
        List<CaliberBrief> candidates = List.of(
                new CaliberBrief("MT-IN-COST-002", "住院次均费用"),
                new CaliberBrief("MT-OUT-REVENUE-004", "门诊收入金额"));
        return new ModelRankingRequest("v_fee_detail_sample", 1, "住院次均费用(元)",
                List.of("9800.00", "10250.00"), candidates);
    }

    /** 合规的排序响应：第一名给 0.99，用来验证封顶。 */
    private static String okBody() {
        return chatCompletion("{\"ranked\":["
                + "{\"caliber_code\":\"MT-IN-COST-002\",\"caliber_name\":\"住院次均费用\","
                + "\"confidence\":0.99,\"reason\":\"列名与口径名一致且单位同为元\"},"
                + "{\"caliber_code\":\"MT-OUT-REVENUE-004\",\"caliber_name\":\"门诊收入金额\","
                + "\"confidence\":0.12,\"reason\":\"同为金额但收支方向不同\"}"
                + "],\"explanation\":\"该列是住院侧的费用汇总口径\"}");
    }

    /** 把助手消息内容包成标准 chat completion 外壳；由 Jackson 负责转义。 */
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