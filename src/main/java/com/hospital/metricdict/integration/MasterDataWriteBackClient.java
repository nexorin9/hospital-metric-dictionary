package com.hospital.metricdict.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hospital.metricdict.error.DictionaryErrorCode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 集成面 C：院内指标字典<b>主数据写回</b>客户端（A、B 两个只读面之外的唯一写入面）。
 *
 * <p>人工确认之后的发布动作，落盘走这里三个端点，顺序固定：
 *
 * <ol>
 *   <li>{@code PUT {base}/api/dict/metric-mapping/{id}}——把本次确认的<b>映射元素</b>
 *       （报表视图 + 列序 + 列名 + 来源码表 + 样例值指纹）逐条挂到口径上；</li>
 *   <li>{@code POST {base}/api/dict/field-semantics}——登记该口径的<b>字段语义</b>，
 *       让下游知道这些字段按什么口径取数；</li>
 *   <li>{@code POST {base}/api/dict/metric/{code}/versions}——提交口径<b>版本</b>，
 *       这一步成功才算整条写回成功。</li>
 * </ol>
 *
 * <p><b>凭据只从环境变量读</b>：{@code DICT_WRITE_BASE_URL} / {@code DICT_WRITE_TOKEN}，
 * 令牌非空时以 {@code Authorization: Bearer ...} 随请求发出，不硬编码、不进日志、
 * 不进返回值、不进错误消息。
 *
 * <p><b>未接入即明说没接入</b>：{@code DICT_WRITE_BASE_URL} 为空时三个入口都返回
 * {@link DictionaryErrorCode#DICT_NOT_CONFIGURED}，<b>不回落任何本地假接口</b>。
 * 假装写回成功，比明确报「未接入」危险得多——口径会在院内不存在的情况下显示已发布。
 *
 * <p><b>字段规范先于请求</b>：口径编码、版本、映射元素、字段语义、确认人、确认时间
 * 缺一即拒绝（{@link PublishCommand#requireComplete()}），<b>一个字节都不发出去</b>。
 */
public final class MasterDataWriteBackClient {

    /** 生产端点与凭据的环境变量位。 */
    public static final String ENV_BASE_URL = "DICT_WRITE_BASE_URL";
    public static final String ENV_TOKEN = "DICT_WRITE_TOKEN";

    public static final String PATH_MAPPING = "api/dict/metric-mapping/";
    public static final String PATH_VERSIONS = "api/dict/metric/%s/versions";
    public static final String PATH_FIELD_SEMANTICS = "api/dict/field-semantics";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 一次 HTTP 往返的最小抽象：生产用 {@link #httpTransport()}，测试用夹具替身。 */
    public record Response(int status, String body) {
    }

    /** 传输层：只暴露一次方法+URL+请求体，便于协议兼容性测试逐字段断言请求。 */
    @FunctionalInterface
    public interface Transport {
        Response send(String method, String url, String body, Map<String, String> headers) throws Exception;
    }

    private final String baseUrl;
    private final String token;
    private final Duration timeout;
    private final Transport transport;

    private MasterDataWriteBackClient(String baseUrl, String token, Duration timeout, Transport transport) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.token = token == null ? "" : token.trim();
        this.timeout = timeout == null ? Duration.ofSeconds(5) : timeout;
        this.transport = transport;
    }

    /** 生产入口：端点与凭据全部来自环境变量，不硬编码。 */
    public static MasterDataWriteBackClient fromEnv() {
        return fromEnv(System.getenv(ENV_BASE_URL), System.getenv(ENV_TOKEN));
    }

    public static MasterDataWriteBackClient fromEnv(String baseUrl, String token) {
        return new MasterDataWriteBackClient(baseUrl, token, Duration.ofSeconds(5), httpTransport());
    }

    /** 测试装配：显式给端点与传输层（传输层可以是脱敏夹具替身）。 */
    public static MasterDataWriteBackClient of(String baseUrl, String token, Duration timeout, Transport transport) {
        return new MasterDataWriteBackClient(baseUrl, token, timeout, transport);
    }

    public String baseUrl() {
        return baseUrl;
    }

    public boolean configured() {
        return !baseUrl.isEmpty();
    }

    // ------------------------------------------------------ 端点 1：映射元素

    /** {@code PUT {base}/api/dict/metric-mapping/{id}}，挂载一条报表列 → 口径的映射。 */
    public WriteBackResult putMapping(PublishCommand command, PublishCommand.MappingElement element) {
        command.requireComplete();
        element.requireComplete();
        String url = endpoint(PATH_MAPPING + URLEncoder.encode(
                element.mappingId(command.caliberCode(), command.version()), StandardCharsets.UTF_8));
        ObjectNode body = buildMappingBody(command, element);
        return send(command, "PUT", url, body, "映射元素");
    }

    /**
     * 映射元素请求体字段规范。
     *
     * <p>{@code sampleFingerprint} 一并带上：确认之后样例形态若变了，对端可据此发现
     * 「这条列映射当初确认的样本已经不存在」，而不是默默沿用一份对不上的口径。
     */
    public ObjectNode buildMappingBody(PublishCommand command, PublishCommand.MappingElement element) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("mappingId", element.mappingId(command.caliberCode(), command.version()));
        n.put("caliberCode", command.caliberCode());
        n.put("version", command.version());
        n.put("viewName", element.viewName());
        n.put("columnOrdinal", element.columnOrdinal());
        n.put("columnName", element.columnName());
        n.put("sourceSystem", element.sourceSystem());
        n.put("sampleFingerprint", element.sampleFingerprint());
        n.put("confirmedBy", command.confirmer());
        n.put("confirmedAt", command.confirmedAt().toString());
        String key = command.idempotencyKeyOrEmpty();
        if (!key.isEmpty()) {
            n.put("idempotencyKey", key);
        }
        return n;
    }

    // ------------------------------------------------------ 端点 2：字段语义

    /** {@code POST {base}/api/dict/field-semantics}，登记本次确认覆盖的字段语义。 */
    public WriteBackResult postFieldSemantics(PublishCommand command) {
        command.requireComplete();
        String url = endpoint(PATH_FIELD_SEMANTICS);
        return send(command, "POST", url, buildFieldSemanticsBody(command), "字段语义");
    }

    public ObjectNode buildFieldSemanticsBody(PublishCommand command) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("caliberCode", command.caliberCode());
        n.put("version", command.version());
        ArrayNode arr = n.putArray("fieldSemantics");
        for (PublishCommand.FieldSemantics f : command.fieldSemantics()) {
            ObjectNode x = arr.addObject();
            x.put("fieldName", f.fieldName());
            x.put("semanticType", f.semanticType());
            x.put("description", f.description());
        }
        n.put("confirmedBy", command.confirmer());
        n.put("confirmedAt", command.confirmedAt().toString());
        String key = command.idempotencyKeyOrEmpty();
        if (!key.isEmpty()) {
            n.put("idempotencyKey", key);
        }
        return n;
    }

    // ------------------------------------------------------ 端点 3：口径版本

    /**
     * {@code POST {base}/api/dict/metric/{code}/versions}，提交口径版本。
     * 这一步 2xx 才算整条写回成功，调用方据此才允许把本地口径置「已发布」。
     */
    public WriteBackResult postCaliberVersion(PublishCommand command) {
        command.requireComplete();
        String url = endpoint(PATH_VERSIONS.formatted(
                URLEncoder.encode(command.caliberCode(), StandardCharsets.UTF_8)));
        return send(command, "POST", url, buildVersionBody(command), "口径版本");
    }

    public ObjectNode buildVersionBody(PublishCommand command) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("caliberCode", command.caliberCode());
        n.put("version", command.version());
        n.put("confirmedBy", command.confirmer());
        n.put("confirmedAt", command.confirmedAt().toString());
        ArrayNode arr = n.putArray("mappingIds");
        for (PublishCommand.MappingElement m : command.mappings()) {
            arr.add(m.mappingId(command.caliberCode(), command.version()));
        }
        String key = command.idempotencyKeyOrEmpty();
        if (!key.isEmpty()) {
            n.put("idempotencyKey", key);
        }
        return n;
    }

    // ------------------------------------------------------------ 三态判读

    /**
     * 发送并判读对端响应。三态是本产品 usefulness 的承载点：
     * <ul>
     *   <li>2xx → {@code ok=true}；</li>
     *   <li>4xx → {@link DictionaryErrorCode#DICT_CLIENT_ERROR}，请求本身有问题，重放前要先改字段；</li>
     *   <li>5xx / 连不通 → 服务侧问题，重放前不改业务判断。</li>
     * </ul>
     * 任何非 2xx 都<b>不抛异常打断流程</b>，而是返回 ok=false，
     * 由调用方决定状态与入队——状态推进权必须收在一处。
     */
    private WriteBackResult send(PublishCommand command, String method, String url,
                                 ObjectNode body, String what) {
        if (!configured()) {
            return WriteBackResult.failure(url, method, 0, DictionaryErrorCode.DICT_NOT_CONFIGURED,
                    ("未接入院内主数据服务：请设置环境变量 %s 后再发布口径；"
                            + "未接入时口径一律保持「待确认」，本产品不假装写回成功").formatted(ENV_BASE_URL));
        }
        String payload;
        try {
            payload = MAPPER.writeValueAsString(body);
        } catch (IOException e) {
            return WriteBackResult.failure(url, method, 0, DictionaryErrorCode.DICT_RESPONSE_MALFORMED,
                    "构造%s写回请求体失败：%s".formatted(what, e.getMessage()));
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json; charset=utf-8");
        headers.put("Accept", "application/json");
        if (!token.isEmpty()) {
            headers.put("Authorization", "Bearer " + token);
        }
        String key = command.idempotencyKeyOrEmpty();
        if (!key.isEmpty()) {
            headers.put("Idempotency-Key", key);
        }

        Response resp;
        try {
            resp = transport.send(method, url, payload, headers);
        } catch (Exception e) {
            return WriteBackResult.failure(url, method, 0, DictionaryErrorCode.DICT_UNREACHABLE,
                    "院内主数据服务连不通（%s %s）：%s；口径保持待确认待重放"
                            .formatted(method, url, e.getMessage()));
        }
        if (resp == null) {
            return WriteBackResult.failure(url, method, 0, DictionaryErrorCode.DICT_UNREACHABLE,
                    "院内主数据服务未返回任何响应（%s %s）；口径保持待确认待重放".formatted(method, url));
        }
        int s = resp.status();
        if (s / 100 == 2) {
            return judgeAccepted(url, method, s, resp.body(), what);
        }
        if (s / 100 == 4) {
            return WriteBackResult.failure(url, method, s, DictionaryErrorCode.DICT_CLIENT_ERROR,
                    "院内主数据服务拒绝%s写回（HTTP %d）：%s；口径保持待确认，重放前先核对字段规范"
                            .formatted(what, s, brief(resp.body())));
        }
        return WriteBackResult.failure(url, method, s, DictionaryErrorCode.DICT_SERVER_ERROR,
                "院内主数据服务内部错误（%s 写回 HTTP %d）：%s；口径保持待确认待重放"
                        .formatted(what, s, brief(resp.body())));
    }

    /**
     * 2xx 之后还要看一层返回体里的成功标志。
     *
     * <p>为什么 2xx 也要核：主数据服务常在网关层先回 200 再异步落库，或网关统一包一层
     * {@code {"accepted": false, ...}}。若不看这个标志，就会把「网关收下了」
     * 当成「主数据里有了」——而口径一旦显示已发布，下游会直接按它取数。
     *
     * <p>取不到 {@code accepted} 字段时按 2xx 认定成功：{@code 204 No Content}
     * 与空响应体是合法成功回执，不强求对端带标志位。
     */
    private WriteBackResult judgeAccepted(String url, String method, int status, String body, String what) {
        String flag = readAcceptedFlag(body);
        if (flag.isEmpty() || isTruthy(flag)) {
            return WriteBackResult.success(url, method, status, "%s 写回成功（HTTP %d）".formatted(what, status));
        }
        return WriteBackResult.failure(url, method, status, DictionaryErrorCode.DICT_RESPONSE_MALFORMED,
                "%s 写回返回 HTTP %d 但 accepted=%s，对端并未确认落库；口径保持待确认待重放：%s"
                        .formatted(what, status, flag, brief(body)));
    }

    private static boolean isTruthy(String flag) {
        String f = flag.trim().toLowerCase(java.util.Locale.ROOT);
        return "true".equals(f) || "1".equals(f) || "ok".equals(f) || "success".equals(f);
    }

    /** 从对端响应体里读本产品约定的成功标志（字段缺失或不可解析返回空串）。 */
    public static String readAcceptedFlag(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode flag = root.path("accepted");
            return flag.isMissingNode() || flag.isNull() ? "" : flag.asText("");
        } catch (IOException e) {
            return "";
        }
    }

    private String endpoint(String path) {
        String b = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return b + "/" + path;
    }

    private static String brief(String body) {
        if (body == null || body.isBlank()) {
            return "（空响应体）";
        }
        String s = body.strip().replaceAll("\\s+", " ");
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    /** 生产传输层：JDK HttpClient，JSON 交互。 */
    public static Transport httpTransport() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        return (method, url, body, headers) -> {
            HttpRequest.BodyPublisher publisher =
                    HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10));
            if ("PUT".equalsIgnoreCase(method)) {
                b.PUT(publisher);
            } else {
                b.POST(publisher);
            }
            headers.forEach(b::header);
            HttpResponse<String> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(resp.statusCode(), resp.body());
        };
    }
}