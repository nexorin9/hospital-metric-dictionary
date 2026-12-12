package com.hospital.metricdict.terms;

import com.hospital.metricdict.error.DictionaryErrorCode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 院内术语服务对接探针（集成面 B 的能力门）。
 *
 * <p>口径名与院内术语的对照要走院内 FHIR R4 术语服务：{@code GET {base}/metadata} 读能力声明，
 * {@code POST ValueSet/$expand} 展开同义词，{@code POST ConceptMap/[id]/$translate} 做术语翻译。
 * 本类只做两件事，顺序不可颠倒：
 *
 * <ol>
 *   <li><b>未配置就明说没配置</b>——{@code FHIR_TERMINOLOGY_BASE} 为空时返回
 *       {@code TERMS_NOT_CONFIGURED}、同义词结果为空，<b>不回落本地假接口</b>；
 *       本地没有任何一份「术语对照表」可以假装对接成功，假装成功才是把口径对照做错的最大来源；</li>
 *   <li><b>配置了就真发一次 HTTP</b>——打 {@code {base}/metadata}，只有拿到 FHIR 能力声明
 *       才算对接端点真的存在。</li>
 * </ol>
 *
 * <p>凭据位：{@code FHIR_TERMINOLOGY_BASE} 由环境变量注入；需要认证的院内端点再配
 * {@code FHIR_TERMINOLOGY_TOKEN}（非空时以 Bearer 头随请求发出，不写入日志与响应体）。
 */
public final class TerminologyClient {

    /** 未配置对接端点时的状态文字，直接显示在界面上。 */
    public static final String STATUS_NOT_CONFIGURED = "未配置对接端点";
    /** 配置了但探不通。 */
    public static final String STATUS_UNREACHABLE = "已配置但连不通";
    /** 配置了且能力声明可达。 */
    public static final String STATUS_ONLINE = "已连通";

    /**
     * 一次探测的结果。
     *
     * @param status    三态之一，供界面直接显示
     * @param baseUrl   对接端点（未配置时为空串，不泄漏任何凭据）
     * @param online    是否真的取到了 FHIR 能力声明
     * @param errorCode 未配置时为 TERMS_NOT_CONFIGURED；已配置但连不通时为空串（属运行故障，不属配置缺陷）
     * @param message   面向信息科的可读说明
     * @param resources 能力声明中可见的 ValueSet / CodeSystem，取不到时为空列表
     */
    public record Check(String status, String baseUrl, boolean online, String errorCode,
                        String message, List<String> resources) {
        public Check {
            resources = List.copyOf(resources);
        }

        /** 用 is 前缀：JSON 里落成 configured 字段（页面与接口都要能直接看到「配没配」）。 */
        public boolean isConfigured() {
            return !baseUrl.isEmpty();
        }
    }

    private final String baseUrl;
    private final String token;
    private final Duration timeout;

    private TerminologyClient(String baseUrl, String token, Duration timeout) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.token = token == null ? "" : token.trim();
        this.timeout = timeout;
    }

    /** 对接端点与凭据一律从环境变量读，不硬编码。 */
    public static TerminologyClient fromEnv(String baseUrl, String token, Duration timeout) {
        return new TerminologyClient(baseUrl, token, timeout == null ? Duration.ofSeconds(3) : timeout);
    }

    public String baseUrl() {
        return baseUrl;
    }

    public boolean configured() {
        return !baseUrl.isEmpty();
    }

    /**
     * 探测院内术语服务。探不通不等于未配置——两者在界面上必须分开说，
     * 否则信息科会去改环境变量而不是去查网络。
     */
    public Check check() {
        if (!configured()) {
            return new Check(STATUS_NOT_CONFIGURED, "", false, DictionaryErrorCode.TERMS_NOT_CONFIGURED.name(),
                    "未配置 FHIR_TERMINOLOGY_BASE，本次不返回任何术语对照结果（不回落本地假接口）",
                    List.of());
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).build();
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl.endsWith("/") ? baseUrl + "metadata" : baseUrl + "/metadata"))
                .timeout(timeout)
                .header("Accept", "application/fhir+json");
        if (!token.isEmpty()) {
            req.header("Authorization", "Bearer " + token);
        }
        try {
            HttpResponse<String> resp = client.send(req.GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                return new Check(STATUS_UNREACHABLE, baseUrl, false, "",
                        "术语服务返回 HTTP %d，未取到 FHIR 能力声明".formatted(resp.statusCode()), List.of());
            }
            List<String> resources = declaredResources(resp.body());
            return new Check(STATUS_ONLINE, baseUrl, true, "",
                    "已取到 FHIR 能力声明，可见术语资源 %d 个".formatted(resources.size()), resources);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Check(STATUS_UNREACHABLE, baseUrl, false, "", "术语服务探测被中断", List.of());
        } catch (Exception e) {
            return new Check(STATUS_UNREACHABLE, baseUrl, false, "",
                    "术语服务探测失败：%s".formatted(e.getClass().getSimpleName()), List.of());
        }
    }

    /**
     * 从能力声明正文里粗取资源名。刻意不引 JSON 解析器：这段结果只用于界面上说明
     * 「对接端点确实存在」，不参与任何口径判定，解析失败时给空列表即可。
     */
    private static List<String> declaredResources(String body) {
        List<String> out = new ArrayList<>();
        if (body == null || body.isBlank()) {
            return out;
        }
        Matcher block = Pattern.compile("\"resourceType\"\\s*:\\s*\"(ValueSet|CodeSystem|ConceptMap)\"").matcher(body);
        while (block.find() && out.size() < 20) {
            Matcher name = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
            int from = block.end();
            int limit = Math.min(body.length(), from + 400);
            if (name.find(from) && name.start() < limit) {
                String value = name.group(1);
                if (!out.contains(value)) {
                    out.add(value);
                }
            }
        }
        return out;
    }
}