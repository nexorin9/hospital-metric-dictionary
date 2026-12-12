package com.hospital.metricdict.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.prompt.PromptIdentity;
import com.hospital.metricdict.prompt.PromptTemplateRef;
import com.hospital.metricdict.prompt.PromptTemplateRegistry;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * OpenAI-compatible 模型网关实现。全项目<b>只有这一处</b>直接发模型 HTTP 请求。
 *
 * <p>协议形状（就是 OpenAI chat completions）：
 * <pre>
 * POST {base}/v1/chat/completions
 * Authorization: Bearer {MODEL_API_KEY}      （凭据为空时该头不发，院内自建端点免认证）
 * Content-Type: application/json
 * {
 *   "model": "...",
 *   "messages": [
 *     {"role":"system","content":"...只允许在给定候选集内排序，不得新增口径..."},
 *     {"role":"user","content":"{...列三元组、样例形态摘要、候选口径集...}"}
 *   ],
 *   "response_format": {"type":"json_object"},
 *   "temperature": 0
 * }
 * </pre>
 *
 * <p>响应校验是<b>白名单式</b>的：逐字段核对 {@code choices[0].message.content} 里
 * 的 JSON，任何缺字段、类型不对、越界值、口径编码不在候选集内，
 * 一律抛 {@link ModelFailureKind#SCHEMA_INVALID}。<b>刻意不做「取第一个字段当结果」的兜底</b>——
 * 那正是把模型幻觉悄悄变成口径映射的路径。
 */
public final class OpenAiCompatibleModelGateway implements ModelGateway {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 系统提示词里把「不新增口径」写成硬约束，与解析层的候选集校验互为两道闸。 */
    private static final String SYSTEM_PROMPT = """
            你是医院统计口径字典的字段挂载辅助。你只能对给定候选口径做语义排序与理由说明。
            硬约束：
            1. 只能使用候选集合中给出的 caliber_code，禁止发明候选集之外的口径；
            2. 不做诊断、不给治疗建议、不决定任何口径生效；
            3. 只依据列名、样例值形态与候选口径名称判断，不要臆测业务含义；
            4. 只输出 JSON 对象，不要输出解释性文字或代码块围栏。
            输出格式：{"ranked":[{"caliber_code":"...","caliber_name":"...","confidence":0.0,"reason":"..."}],"explanation":"..."}
            ranked 按匹配可能性从高到低排列，confidence 取值区间 [0,1]，reason 为一句中文理由。
            """;

    /**
     * 系统提示在模板表里的 id。正文从 {@link #SYSTEM_PROMPT} 起版，
     * 此后每次改词都 {@code revise} 成新版本，而不是就地改字符串——
     * 只有这样，审计行里的「v1 + 指纹」才真的对应一段可复现的提示。
     */
    public static final String SYSTEM_TEMPLATE_ID = PromptTemplateRegistry.FIELD_RANKING_SYSTEM;

    private final ModelGatewayConfig config;
    private final HttpClient client;
    private final PromptTemplateRegistry templates;

    public OpenAiCompatibleModelGateway(ModelGatewayConfig config) {
        this(config, HttpClient.newBuilder()
                .connectTimeout(config == null ? ModelGatewayConfig.DEFAULT_TIMEOUT
                        : (config.timeout().toMillis() < 2000 ? config.timeout() : Duration.ofSeconds(2)))
                .build());
    }

    public OpenAiCompatibleModelGateway(ModelGatewayConfig config, HttpClient client) {
        this(config, client, defaultRegistry());
    }

    /**
     * 传入院内提示模板表。表里若已有该模板，则以<b>库里的当前版</b>为准发提示——
     * 这正是「改版后老审计行仍指向老版本」的前提：模板改了，旧行不会被追认成新版本。
     */
    public OpenAiCompatibleModelGateway(ModelGatewayConfig config, HttpClient client,
                                        PromptTemplateRegistry templates) {
        this.config = config;
        this.client = client;
        this.templates = templates == null ? defaultRegistry() : templates;
    }

    /**
     * 没有接模板表时的兜底：起一个内存版，把 {@link #SYSTEM_PROMPT} 登记成 v1。
     * 内存版不会丢——同一进程内模板版本可查可 diff，只是重启后回到 v1，
     * 这条边界在 {@link PromptTemplateRegistry} 的 javadoc 里也写明了。
     */
    private static PromptTemplateRegistry defaultRegistry() {
        PromptTemplateRegistry r = new PromptTemplateRegistry();
        r.register(SYSTEM_TEMPLATE_ID, SYSTEM_PROMPT);
        return r;
    }

    /** 对接端点与凭据全部来自环境变量，不在代码里写死任何厂商地址。 */
    public static OpenAiCompatibleModelGateway fromEnv() {
        return new OpenAiCompatibleModelGateway(ModelGatewayConfig.fromEnv());
    }

    public ModelGatewayConfig config() {
        return config;
    }

    @Override
    public boolean configured() {
        return config != null && config.configured();
    }

    @Override
    public String describe() {
        return config == null ? "未配置对接端点" : config.describe();
    }

    @Override
    public String modelName() {
        return config == null ? "" : config.model();
    }

    /**
     * 本实现<b>确实</b>会拼请求体，所以这个指针是真话：模板表里当前第几版，
     * 回放时就能对上审计行里的版本号。未配置端点时依然给得出来——
     * 「当时挂的是哪张模板」和「这次有没有真的发出去」是两件事。
     */
    @Override
    public PromptTemplateRef promptTemplateRef() {
        return templates.currentRef(SYSTEM_TEMPLATE_ID);
    }

    @Override
    public PromptIdentity promptIdentity(ModelRankingRequest request) {
        PromptTemplateRef tpl = promptTemplateRef();
        if (!tpl.present() || request == null) {
            return new PromptIdentity(tpl, ModelCallAudit.EMPTY_DIGEST);
        }
        // 指纹覆盖「这一版系统提示 + 这一列的入参摘要」，与实际外发的两段消息一一对应。
        String assembled = templates.currentBody(SYSTEM_TEMPLATE_ID) + "\n" + userPayload(request).toString();
        return new PromptIdentity(tpl, ModelCallAudit.digestOf(assembled));
    }

    /** 当前实际使用的系统提示正文（取模板表当前版，不取编译期常量）。 */
    private String systemPrompt() {
        return templates.currentBody(SYSTEM_TEMPLATE_ID);
    }

    @Override
    public ModelRanking rank(ModelRankingRequest request) {
        if (request == null) {
            throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID, "模型排序请求为空，没有可排的列");
        }
        // 未配置就明说没配置：整条模型路径不产出候选，由确定性路径独立承担。
        // 这里绝不回落本地假模型——假模型排出来的序会被人当成模型意见去复核。
        if (config == null) {
            throw new ModelCallException(ModelFailureKind.NOT_CONFIGURED,
                    "院内模型服务未配置：请通过环境变量 %s 指向 OpenAI-compatible 对接端点",
                    ModelGatewayConfig.ENV_BASE_URL);
        }
        config.requireConfigured();

        String payload = buildRequestBody(request);
        Instant startedAt = Instant.now();
        long began = System.nanoTime();

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(config.chatCompletionsEndpoint()))
                .timeout(config.timeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, java.nio.charset.StandardCharsets.UTF_8));
        // 凭据为空是院内自建端点的正常形态，此时不发 Authorization 头，而不是发一个空 Bearer。
        if (config.sendsAuthorization()) {
            builder.header("Authorization", "Bearer " + config.apiKey());
        }

        HttpResponse<String> resp;
        try {
            resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new ModelCallException(ModelFailureKind.TIMEOUT,
                    "模型服务 %s 在 %d 秒内未响应（%s），本轮退回确定性路径",
                    redact(config.chatCompletionsEndpoint()), config.timeout().toSeconds(),
                    e.getClass().getSimpleName(), e);
        } catch (ConnectException | UnknownHostException e) {
            throw new ModelCallException(ModelFailureKind.CONNECTION_REFUSED,
                    "模型服务 %s 连不通（%s），本轮退回确定性路径",
                    redact(config.chatCompletionsEndpoint()), e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelCallException(ModelFailureKind.CONNECTION_REFUSED,
                    "模型服务 %s 调用被中断，本轮退回确定性路径",
                    redact(config.chatCompletionsEndpoint()), e);
        } catch (IOException e) {
            throw new ModelCallException(ModelFailureKind.CONNECTION_REFUSED,
                    "模型服务 %s 通信失败（%s），本轮退回确定性路径",
                    redact(config.chatCompletionsEndpoint()), e.getClass().getSimpleName(), e);
        }

        long latencyMs = (System.nanoTime() - began) / 1_000_000L;
        int status = resp.statusCode();
        if (status / 100 == 4) {
            throw new ModelCallException(ModelFailureKind.CLIENT_ERROR,
                    "模型服务 %s 拒绝本次请求：HTTP %d（%s）；请检查 %s 与 %s 是否与院内端点一致",
                    redact(config.chatCompletionsEndpoint()), status, firstLine(resp.body()),
                    ModelGatewayConfig.ENV_API_KEY, ModelGatewayConfig.ENV_MODEL);
        }
        if (status / 100 == 5) {
            throw new ModelCallException(ModelFailureKind.SERVER_ERROR,
                    "模型服务 %s 内部错误：HTTP %d，本轮退回确定性路径",
                    redact(config.chatCompletionsEndpoint()), status);
        }
        if (status / 100 != 2) {
            throw new ModelCallException(ModelFailureKind.SERVER_ERROR,
                    "模型服务 %s 返回非预期状态码 HTTP %d，本轮退回确定性路径",
                    redact(config.chatCompletionsEndpoint()), status);
        }

        ModelCallMeta meta = new ModelCallMeta(redact(config.chatCompletionsEndpoint()), config.model(),
                startedAt, latencyMs, request.candidates().size(), payload.length(), "",
                config.sendsAuthorization(), promptIdentity(request));
        return parseRanking(resp.body(), request, meta);
    }

    /**
     * 构造 OpenAI-compatible 请求体。入参只含候选集内口径与脱敏后的列形态摘要，
     * 整表数据、其他列、院内口径表达式一律不出现在请求体里。
     */
    private String buildRequestBody(ModelRankingRequest request) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("model", config.model());
        root.put("temperature", 0);
        ObjectNode responseFormat = root.putObject("response_format");
        responseFormat.put("type", "json_object");

        ArrayNode messages = root.putArray("messages");
        ObjectNode sys = messages.addObject();
        sys.put("role", "system");
        sys.put("content", systemPrompt());
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        user.put("content", userPayload(request).toString());

        return root.toString();
    }

    /** 用户消息里那份结构化入参。字段名刻意用院内口径字典自己的说法。 */
    private ObjectNode userPayload(ModelRankingRequest request) {
        ObjectNode p = MAPPER.createObjectNode();
        ObjectNode col = p.putObject("column");
        col.put("view_name", request.viewName());
        col.put("col_ordinal", request.colOrdinal());
        col.put("col_name", request.colName());
        ArrayNode samples = col.putArray("sample_values");
        request.sampleSummary().forEach(samples::add);
        ArrayNode cands = p.putArray("candidates");
        for (CaliberBrief c : request.candidates()) {
            ObjectNode n = cands.addObject();
            n.put("caliber_code", c.caliberCode());
            n.put("caliber_name", c.caliberName());
        }
        return p;
    }

    /**
     * 解析并逐字段校验模型返回。校验不通过一律抛 SCHEMA_INVALID，
     * 绝不返回部分结果、也绝不按首字段兜底。
     */
    private ModelRanking parseRanking(String body, ModelRankingRequest request, ModelCallMeta baseMeta) {
        JsonNode root;
        try {
            root = MAPPER.readTree(body == null ? "" : body);
        } catch (IOException e) {
            throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                    "模型返回体不是合法 JSON（%s），本轮退回确定性路径", e.getClass().getSimpleName(), e);
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                    "模型返回体缺少 choices 数组，无法定位助手消息内容");
        }
        JsonNode contentNode = choices.get(0).path("message").path("content");
        if (!contentNode.isTextual() || contentNode.asText().isBlank()) {
            throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                    "模型返回体的 choices[0].message.content 缺失或非文本");
        }
        String finishReason = choices.get(0).path("finish_reason").asText("");

        JsonNode payload;
        try {
            payload = MAPPER.readTree(stripCodeFence(contentNode.asText()));
        } catch (IOException e) {
            throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                    "模型消息内容不是合法 JSON（%s），拒绝按首字段兜底取值", e.getClass().getSimpleName(), e);
        }
        JsonNode rankedNode = payload.path("ranked");
        if (!rankedNode.isArray() || rankedNode.isEmpty()) {
            throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                    "模型返回体缺少非空 ranked 数组，无法给出排序");
        }

        List<MatchCandidate> ranked = new ArrayList<>();
        int i = 0;
        for (JsonNode item : rankedNode) {
            i++;
            if (!item.isObject()) {
                throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                        "ranked 第 %d 项不是 JSON 对象", i);
            }
            JsonNode codeNode = item.path("caliber_code");
            if (!codeNode.isTextual() || codeNode.asText().isBlank()) {
                throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                        "ranked 第 %d 项缺少文本字段 caliber_code", i);
            }
            String code = codeNode.asText();
            if (!request.containsCaliber(code)) {
                throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                        "ranked 第 %d 项的 caliber_code='%s' 不在本次候选集内；"
                                + "候选集外口径一律拒收（模型不得自行新增口径）", i, code);
            }
            JsonNode confNode = item.path("confidence");
            if (!confNode.isNumber()) {
                throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                        "ranked 第 %d 项的 confidence 缺失或非数值", i);
            }
            double conf = confNode.asDouble();
            if (conf < 0 || conf > 1) {
                throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                        "ranked 第 %d 项的 confidence=%s 越界，取值必须在 [0,1] 内", i, conf);
            }
            JsonNode nameNode = item.path("caliber_name");
            if (!nameNode.isTextual() || nameNode.asText().isBlank()) {
                throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                        "ranked 第 %d 项缺少文本字段 caliber_name", i);
            }
            JsonNode reasonNode = item.path("reason");
            if (!reasonNode.isTextual() || reasonNode.asText().isBlank()) {
                throw new ModelCallException(ModelFailureKind.SCHEMA_INVALID,
                        "ranked 第 %d 项缺少文本字段 reason；没有理由的候选不交给人工复核", i);
            }
            // 置信度封顶：模型路径不允许盖过确定性路径。
            double capped = Math.min(conf, ModelRanking.MODEL_CONFIDENCE_CAP);
            ranked.add(new MatchCandidate(code, nameNode.asText(), MatchPath.MODEL, capped, reasonNode.asText()));
        }

        // 若模型未按分值降序给出，按 confidence 兜底排序，保证「排第一即最像」。
        ranked.sort(Comparator.comparingDouble(MatchCandidate::confidence).reversed());

        String explanation = payload.path("explanation").asText("");
        ModelCallMeta meta = new ModelCallMeta(baseMeta.baseUrl(), baseMeta.model(), baseMeta.requestedAt(),
                baseMeta.latencyMs(), baseMeta.candidateCount(), baseMeta.promptChars(),
                finishReason, baseMeta.authorizationSent(), baseMeta.prompt());
        return new ModelRanking(ranked, explanation, meta);
    }

    /** 不少自建端点会把 JSON 包在 ```json 围栏里，先剥掉再解析——这是形态兼容，不是结构兜底。 */
    private static String stripCodeFence(String text) {
        String t = text.trim();
        if (!t.startsWith("```")) {
            return t;
        }
        int firstNewline = t.indexOf('\n');
        int lastFence = t.lastIndexOf("```");
        if (firstNewline < 0 || lastFence <= firstNewline) {
            return t;
        }
        return t.substring(firstNewline + 1, lastFence).trim();
    }

    private static String firstLine(String body) {
        if (body == null || body.isBlank()) {
            return "响应体为空";
        }
        String line = body.strip().lines().findFirst().orElse("");
        return line.length() <= 160 ? line : line.substring(0, 160) + "…";
    }

    /** 端点里若带了 userinfo 形态的凭据则抹掉，保证异常消息可安全落日志。 */
    private static String redact(String endpoint) {
        if (endpoint == null) {
            return "";
        }
        return endpoint.replaceAll("(?i)(https?://)[^/@\\s]+@", "$1***@");
    }
}