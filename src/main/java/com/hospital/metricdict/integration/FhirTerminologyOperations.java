package com.hospital.metricdict.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 集成面 B：院内 FHIR R4 术语服务的两个只读操作。
 *
 * <p>只做两件事，都是 FHIR R4 规范里的标准交互，不自造协议：
 *
 * <ol>
 *   <li>{@code POST {base}/ValueSet/$expand}——把一条 ValueSet 展开成候选概念集，
 *       对应「院内口径候选集」这一步；</li>
 *   <li>{@code POST {base}/ConceptMap/[id]/$translate}——在两个 code system 之间翻译，
 *       对应「厂商导出列 ↔ 院内口径」这一步。</li>
 * </ol>
 *
 * <p>出参一律按 FHIR R4 {@code Parameters} 读 {@code parameter[]}：先取
 * {@code name} 以 {@code return} 开头的 0..* 条目，再取 {@code total}。
 * <b>{@code total} 与实际条数不一致时拒绝采用</b>（{@link DictionaryErrorCode#TERMS_TOTAL_MISMATCH}），
 * 因为截断的展开结果会让某一列「看起来没有候选口径」，而真实原因是对端分页没取完——
 * 这正是口径对照最容易做错的地方。
 *
 * <p><b>未配置即明说没配置</b>：{@code TERMINOLOGY_BASE_URL} 为空时两个入口都返回
 * {@link DictionaryErrorCode#TERMS_NOT_CONFIGURED}、结果为空，
 * <b>不回落本地假码表</b>；调用方据此把该列标 {@code 未判定}，而不是当成「无映射」。
 *
 * <p>凭据位：{@code TERMINOLOGY_BASE_URL} / {@code TERMINOLOGY_TOKEN}（非空时随
 * 请求发 Bearer 头，不写入日志与返回值）。
 */
public final class FhirTerminologyOperations {

    /** 生产端点与凭据的环境变量位。 */
    public static final String ENV_BASE_URL = "TERMINOLOGY_BASE_URL";
    public static final String ENV_TOKEN = "TERMINOLOGY_TOKEN";

    /** FHIR R4 {@code Parameters} 出参里，0..* 结果项的 name 一律以此前缀开头。 */
    public static final String RETURN_PREFIX = "return";
    /** FHIR R4 {@code $translate} 的翻译方向参数。 */
    public static final String MODE_CODE_TO_CONCEPT = "code-to-concept";
    public static final String MODE_CONCEPT_TO_CODE = "concept-to-code";
    public static final String MODE_BOTH = "both";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 一次 HTTP 往返的最小抽象：生产用 {@link #httpTransport()}，测试用夹具替身。 */
    public record Response(int status, String body) {
    }

    /**
     * 传输层：只暴露一次 POST，不泄漏 HTTP 细节，便于协议兼容性测试逐字段断言请求。
     *
     * <p>{@link #get(String, Map)} 为默认方法——能力闸门（{@code GET {base}/metadata}）要用它，
     * 但既有只发 POST 的调用方不必改；默认实现显式拒绝，避免把闸门静默当成「已校验过」。
     */
    @FunctionalInterface
    public interface Transport {
        Response post(String url, String body, Map<String, String> headers) throws Exception;

        default Response get(String url, Map<String, String> headers) throws Exception {
            throw new UnsupportedOperationException(
                    "该传输层未实现 GET，无法读取 " + url + " 的 CapabilityStatement；"
                            + "能力闸门不做跳过——未读到服务端声明就不放行术语操作");
        }
    }

    private final String baseUrl;
    private final String token;
    private final Duration timeout;
    private final Transport transport;

    private FhirTerminologyOperations(String baseUrl, String token, Duration timeout, Transport transport) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.token = token == null ? "" : token.trim();
        this.timeout = timeout == null ? Duration.ofSeconds(5) : timeout;
        this.transport = transport;
    }

    /** 生产入口：端点与凭据全部来自环境变量，不硬编码。 */
    public static FhirTerminologyOperations fromEnv() {
        return fromEnv(System.getenv(ENV_BASE_URL), System.getenv(ENV_TOKEN));
    }

    public static FhirTerminologyOperations fromEnv(String baseUrl, String token) {
        return new FhirTerminologyOperations(baseUrl, token, Duration.ofSeconds(5), httpTransport());
    }

    /** 测试装配：显式给端点与传输层（传输层可以是脱敏夹具替身）。 */
    public static FhirTerminologyOperations of(String baseUrl, String token, Duration timeout, Transport transport) {
        return new FhirTerminologyOperations(baseUrl, token, timeout, transport);
    }

    public String baseUrl() {
        return baseUrl;
    }

    public boolean configured() {
        return !baseUrl.isEmpty();
    }

    // ------------------------------------------------------------ $expand

    /**
     * 构造 {@code $expand} 请求体（FHIR R4 {@code Parameters}）。
     *
     * <p>{@code valueSet} 给 ValueSet 的规范 URL（{@code http://...} 或 {@code urn:oid:...}），
     * {@code includeDesignations} 置 {@code true} 时对端才会回中文名——院内口径名多半是中文，
     * 不带 designation 的话候选集只剩一串编码，界面没法给人看。
     */
    public ObjectNode buildExpandRequest(String valueSetUrl, boolean includeDesignations) {
        ObjectNode p = MAPPER.createObjectNode();
        p.put("resourceType", "Parameters");
        ArrayNode parameter = p.putArray("parameter");
        appendString(parameter, "valueSet", requireValueSet(valueSetUrl));
        if (includeDesignations) {
            appendBoolean(parameter, "includeDesignations", true);
        }
        return p;
    }

    /** {@code POST {base}/ValueSet/$expand} 并解析出参。 */
    public ExpandResult expand(String valueSetUrl) {
        return expand(valueSetUrl, true);
    }

    public ExpandResult expand(String valueSetUrl, boolean includeDesignations) {
        if (!configured()) {
            return notConfiguredExpand();
        }
        String url = endpoint("ValueSet/$expand");
        String body;
        try {
            body = MAPPER.writeValueAsString(buildExpandRequest(valueSetUrl, includeDesignations));
        } catch (IOException e) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "构造 $expand 请求体失败：%s", e.getMessage(), e);
        }
        Response resp = send(url, body);
        require2xx(url, resp);
        return parseExpand(resp.body());
    }

    private ExpandResult notConfiguredExpand() {
        throw new DictionaryException(DictionaryErrorCode.TERMS_NOT_CONFIGURED,
                "未配置院内术语服务端点：请设置环境变量 %s 后再展开口径候选集；"
                        + "本产品不以本地假码表冒充院内术语服务（该列标未判定）", ENV_BASE_URL);
    }

    /**
     * 解析 {@code $expand} 的 {@code Parameters} 出参。
     *
     * <p>结果项取 {@code name=return} 且带 {@code valueSet} 的参数，
     * 概念集在其 {@code expansion.contains[]} 里（0..* {@code Coding}）；
     * {@code total} 与实际条数不一致时整体拒绝，不返回部分结果。
     */
    public ExpandResult parseExpand(String body) {
        JsonNode root = parseBody(body, "$expand");
        List<Coding> codings = new ArrayList<>();
        int total = -1;
        for (JsonNode p : root.path("parameter")) {
            String name = p.path("name").asText("");
            if (name.startsWith(RETURN_PREFIX) && p.has("valueSet")) {
                for (JsonNode c : p.path("valueSet").path("expansion").path("contains")) {
                    codings.add(Coding.of(c));
                }
            } else if ("total".equals(name)) {
                total = readInt(p, "valueInteger", "valueUnsignedInt");
            }
        }
        if (total < 0) {
            total = codings.size();
        }
        if (total != codings.size()) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_TOTAL_MISMATCH,
                    "$expand 返回 total=%d 但实际取到 %d 个候选概念，拒绝按部分结果挂载口径"
                            + "（多半是对端分页未取完，请调整取值上限后重取）", total, codings.size());
        }
        return new ExpandResult("", total, codings);
    }

    // ---------------------------------------------------------- $translate

    /**
     * 构造 {@code $translate} 请求体（FHIR R4 {@code Parameters}）。
     *
     * <p>{@code system} / {@code targetSystem} / {@code code} / {@code mode} 四参数齐全才发请求；
     * {@code mode} 为 {@code reverse} 时按 FHIR R4 的反向语义构造
     * （{@code system} 放目标码表、{@code targetSystem} 放来源码表），
     * 语义与 {@code code-to-concept} 完全相反，写反了会把所有列挂到错误口径上。
     *
     * @param mode {@code code-to-concept} / {@code concept-to-code} / {@code both} / {@code reverse}
     */
    public ObjectNode buildTranslateRequest(String system, String targetSystem, String code, String mode) {
        String m = mode == null || mode.isBlank() ? MODE_CODE_TO_CONCEPT : mode.trim();
        String effectiveMode = switch (m) {
            case MODE_CONCEPT_TO_CODE, MODE_BOTH -> m;
            case "reverse" -> MODE_BOTH;
            default -> m;
        };
        String srcSystem = "reverse".equalsIgnoreCase(m) ? targetSystem : system;
        String dstSystem = "reverse".equalsIgnoreCase(m) ? system : targetSystem;
        if (srcSystem == null || srcSystem.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "$translate 缺少 system（来源码表 system），无法构造翻译请求；"
                            + "列↔口径对齐必须有确定的来源码表标识");
        }
        if (dstSystem == null || dstSystem.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "$translate 缺少 targetSystem（目标码表 system，reverse 模式下即来源码表），无法构造翻译请求");
        }
        if (code == null || code.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "$translate 缺少 code（待翻译的列取值），空值不参与翻译");
        }
        ObjectNode p = MAPPER.createObjectNode();
        p.put("resourceType", "Parameters");
        ArrayNode parameter = p.putArray("parameter");
        appendString(parameter, "system", srcSystem);
        appendString(parameter, "targetSystem", dstSystem);
        appendString(parameter, "code", code.trim());
        appendString(parameter, "mode", effectiveMode);
        return p;
    }

    /** {@code POST {base}/ConceptMap/[id]/$translate} 并解析出参。 */
    public TranslateResult translate(String conceptMapId, String system, String targetSystem,
                                     String code, String mode) {
        if (!configured()) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_NOT_CONFIGURED,
                    "未配置院内术语服务端点：请设置环境变量 %s 后再做列↔口径翻译；"
                        + "本产品不以本地假码表冒充院内术语服务（该列标未判定）", ENV_BASE_URL);
        }
        if (conceptMapId == null || conceptMapId.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "$translate 缺少 ConceptMap id：没有映射集就没有确定的源/目标码表对，拒绝自行猜测");
        }
        String url = endpoint("ConceptMap/" + URLEncoder.encode(conceptMapId, StandardCharsets.UTF_8) + "/$translate");
        String body;
        try {
            body = MAPPER.writeValueAsString(buildTranslateRequest(system, targetSystem, code, mode));
        } catch (IOException e) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "构造 $translate 请求体失败：%s", e.getMessage(), e);
        }
        Response resp = send(url, body);
        require2xx(url, resp);
        return parseTranslate(resp.body(), conceptMapId);
    }

    /**
     * 解析 {@code $translate} 的 {@code Parameters} 出参。
     *
     * <p>结果项取 {@code name=return} 且带 {@code valueCoding} 的 0..* 参数，
     * {@code total} 与实际条数不一致时同样整体拒绝。
     */
    public TranslateResult parseTranslate(String body, String conceptMapId) {
        JsonNode root = parseBody(body, "$translate");
        List<Coding> codings = new ArrayList<>();
        int total = -1;
        for (JsonNode p : root.path("parameter")) {
            String name = p.path("name").asText("");
            if (name.startsWith(RETURN_PREFIX) && p.has("valueCoding")) {
                codings.add(Coding.of(p.path("valueCoding")));
            } else if ("total".equals(name)) {
                total = readInt(p, "valueInteger", "valueUnsignedInt");
            }
        }
        if (total < 0) {
            total = codings.size();
        }
        if (total != codings.size()) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_TOTAL_MISMATCH,
                    "$translate 返回 total=%d 但实际取到 %d 条 Coding，拒绝按部分结果挂载口径", total, codings.size());
        }
        return new TranslateResult(conceptMapId, total, codings);
    }

    // ------------------------------------------------------------ 记录类型

    /** FHIR {@code Coding}（出参 0..* 的最小单元）。 */
    public record Coding(String system, String code, String display, String equivalence) {
        static Coding of(JsonNode n) {
            return new Coding(
                    n.path("system").asText(""),
                    n.path("code").asText(""),
                    n.path("display").asText(""),
                    n.path("equivalence").asText(""));
        }

        public String codingText() {
            return display == null || display.isBlank() ? code : code + "（" + display + "）";
        }
    }

    public record ExpandResult(String valueSetUrl, int total, List<Coding> codings) {
        public ExpandResult {
            codings = List.copyOf(codings);
        }
    }

    public record TranslateResult(String conceptMapId, int total, List<Coding> codings) {
        public TranslateResult {
            codings = List.copyOf(codings);
        }
    }

    // ------------------------------------------------------------ 传输小工具

    private String endpoint(String path) {
        String b = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return b + "/" + path;
    }

    private Response send(String url, String body) {
        Map<String, String> headers = fhirHeaders(token);
        try {
            return transport.post(url, body, headers);
        } catch (Exception e) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_UNREACHABLE,
                    "院内术语服务不可达（%s）：%s；该列标未判定，不回落本地假码表", url, e.getMessage(), e);
        }
    }

    /**
     * FHIR R4 JSON 交互的公共请求头。{@code TERMINOLOGY_TOKEN} 为空时整个
     * {@code Authorization} 头都不发（发空 Bearer 会被对端当无效凭据直接拒掉）。
     */
    public static Map<String, String> fhirHeaders(String token) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/fhir+json; charset=utf-8");
        headers.put("Accept", "application/fhir+json");
        if (token != null && !token.isBlank()) {
            headers.put("Authorization", "Bearer " + token.trim());
        }
        return headers;
    }

    private void require2xx(String url, Response resp) {
        if (resp == null) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_UNREACHABLE,
                    "院内术语服务未返回任何响应（%s）；该列标未判定", url);
        }
        int s = resp.status();
        if (s / 100 == 2) {
            return;
        }
        if (s / 100 == 4) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_CLIENT_ERROR,
                    "院内术语服务拒绝本次请求（HTTP %d，%s）：%s", s, url, brief(resp.body()));
        }
        throw new DictionaryException(DictionaryErrorCode.TERMS_SERVER_ERROR,
                "院内术语服务内部错误（HTTP %d，%s）：%s", s, url, brief(resp.body()));
    }

    private static JsonNode parseBody(String body, String op) {
        if (body == null || body.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "院内术语服务 %s 返回空响应体，按 FHIR R4 Parameters 结构无法解析", op);
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (IOException e) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "院内术语服务 %s 返回体不是合法 JSON：%s", op, e.getMessage(), e);
        }
        if (!"Parameters".equals(root.path("resourceType").asText())) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "院内术语服务 %s 返回 resourceType=%s，不是 FHIR R4 Parameters；"
                            + "实际参数集以 GET {base}/metadata 的 CapabilityStatement 为准，拒绝按猜测取值",
                    op, root.path("resourceType").asText("<缺失>"));
        }
        return root;
    }

    private static int readInt(JsonNode p, String... fields) {
        for (String f : fields) {
            if (p.has(f)) {
                return p.path(f).asInt(-1);
            }
        }
        return -1;
    }

    private static void appendString(ArrayNode arr, String name, String value) {
        ObjectNode n = arr.addObject();
        n.put("name", name);
        n.put("valueString", value);
    }

    private static void appendBoolean(ArrayNode arr, String name, boolean value) {
        ObjectNode n = arr.addObject();
        n.put("name", name);
        n.put("valueBoolean", value);
    }

    private static String requireValueSet(String valueSetUrl) {
        if (valueSetUrl == null || valueSetUrl.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "$expand 缺少 ValueSet 规范 URL；没有值集就没有候选口径集");
        }
        String v = valueSetUrl.trim().toLowerCase(Locale.ROOT);
        if (!v.startsWith("http://") && !v.startsWith("https://") && !v.startsWith("urn:")) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "ValueSet 引用 '%s' 不是规范 URL 或 urn 形式，无法在院内术语服务上定位值集",
                    valueSetUrl);
        }
        return valueSetUrl.trim();
    }

    private static String brief(String body) {
        if (body == null || body.isBlank()) {
            return "（空响应体）";
        }
        String s = body.strip().replaceAll("\\s+", " ");
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    /** 生产传输层：JDK HttpClient，FHIR R4 JSON 交互；{@code GET} 用于读 {@code {base}/metadata}。 */
    public static Transport httpTransport() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        return new Transport() {
            @Override
            public Response post(String url, String body, Map<String, String> headers) throws Exception {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
                headers.forEach(b::header);
                HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
                return new Response(resp.statusCode(), resp.body());
            }

            @Override
            public Response get(String url, Map<String, String> headers) throws Exception {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .GET();
                headers.forEach(b::header);
                HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
                return new Response(resp.statusCode(), resp.body());
            }
        };
    }
}
