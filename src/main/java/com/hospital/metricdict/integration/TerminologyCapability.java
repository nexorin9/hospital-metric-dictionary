package com.hospital.metricdict.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 院内术语服务的 {@code CapabilityStatement}（{@code GET {base}/metadata} 的返回体），
 * 只解析<b>校验所需的那几个字段</b>：{@code fhirVersion} 与逐资源声明的操作清单。
 *
 * <p><b>只读所需字段，不臆造参数。</b>FHIR R4 里操作声明有两处等价写法：
 * {@code rest[].resource[].operation[].name}，以及少数实现直接写在
 * {@code rest[].resource[].interaction[].code} 上的操作型 interaction
 * （R4 {@code CapabilityStatementRestResourceInteraction.code} 的取值域本就含
 * {@code expand} / {@code translate} / {@code validate-code}）。两处都算「已声明」，
 * 但<b>都只按服务端写出来的名字收</b>——没有出现的操作一律按「不支持」处理，
 * 不做「大概率支持」式的推测。
 *
 * <p><b>操作标识形如 {@code ValueSet/expand}、{@code ConceptMap/translate}</b>，
 * 与本产品实际要打的两个端点（{@code POST {base}/ValueSet/$expand}、
 * {@code POST {base}/ConceptMap/[id]/$translate}）一一对应，便于缺口直接点名到操作。
 *
 * <p>{@link #fingerprint()} 是能力声明的内容指纹：版本 + 排序后的操作清单。
 * 院内术语服务升级或换 vendor 后声明会变，指纹随之变，
 * 闸门据此判定缓存里的旧结论已过期（见 {@link FhirCapabilityGate}）。
 */
public record TerminologyCapability(String fhirVersion,
                                    String softwareName,
                                    String softwareVersion,
                                    List<String> declaredOperations,
                                    String statementFormat) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 本产品要用的两个操作的规范标识。 */
    public static final String OP_EXPAND = "ValueSet/expand";
    public static final String OP_TRANSLATE = "ConceptMap/translate";

    public TerminologyCapability {
        declaredOperations = List.copyOf(declaredOperations);
    }

    /**
     * 解析 {@code GET {base}/metadata} 返回体。
     *
     * <p>{@code resourceType} 不是 {@code CapabilityStatement} 一律拒绝——对端可能回了
     * 一个 {@code OperationOutcome}（比如没登录）或别家协议的能力声明，
     * 按猜测取值只会让后面每一步都错。
     */
    public static TerminologyCapability parse(String body) {
        if (body == null || body.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "院内术语服务 {base}/metadata 返回空响应体，无法读取 CapabilityStatement；"
                            + "能力闸门不做跳过——未读到服务端声明就不放行术语操作");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (Exception e) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "院内术语服务 {base}/metadata 返回体不是合法 JSON：%s", e.getMessage(), e);
        }
        String resourceType = root.path("resourceType").asText("");
        if (!"CapabilityStatement".equals(resourceType)) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "院内术语服务 {base}/metadata 返回 resourceType=%s，不是 FHIR R4 CapabilityStatement"
                            + "（对端可能回了 OperationOutcome 或别的协议声明）；拒绝按猜测继续对接",
                    resourceType.isEmpty() ? "<缺失>" : resourceType);
        }

        String version = root.path("fhirVersion").asText("");
        String softwareName = root.path("software").path("name").asText("");
        String softwareVersion = root.path("software").path("version").asText("");
        Set<String> formats = new LinkedHashSet<>();
        root.path("format").forEach(f -> formats.add(f.asText("")));

        // TreeSet：清单按字典序输出，声明顺序不同的两次拉取不会让指纹变样。
        Set<String> ops = new TreeSet<>();
        for (JsonNode rest : root.path("rest")) {
            for (JsonNode resource : rest.path("resource")) {
                String type = resource.path("type").asText("");
                if (type.isEmpty()) {
                    continue;
                }
                for (JsonNode op : resource.path("operation")) {
                    String name = op.path("name").asText("");
                    if (!name.isEmpty()) {
                        ops.add(type + "/" + stripDollar(name));
                    }
                }
                for (JsonNode interaction : resource.path("interaction")) {
                    String code = interaction.path("code").asText("");
                    if (isOperationInteraction(code)) {
                        ops.add(type + "/" + stripDollar(code));
                    }
                }
            }
        }
        return new TerminologyCapability(version, softwareName, softwareVersion,
                new ArrayList<>(ops), String.join(",", formats));
    }

    /** R4 规范里以 {@code $} 开头与不开头两种写法都见过，统一去掉前缀再比。 */
    private static String stripDollar(String name) {
        return name.startsWith("$") ? name.substring(1) : name;
    }

    /** R4 {@code CapabilityStatementRestResourceInteraction.code} 中属于「操作」而非「CRUD 交互」的取值。 */
    private static boolean isOperationInteraction(String code) {
        return switch (stripDollar(code)) {
            case "expand", "translate", "validate-code", "lookup", "subsumes", "transform", "validate" -> true;
            default -> false;
        };
    }

    public boolean declares(String qualifiedOperation) {
        return declaredOperations.contains(qualifiedOperation);
    }

    /** 服务端声明的 FHIR 主版本（{@code 4.0.1} / {@code 3.0.2} …）。 */
    public String majorVersion() {
        return fhirVersion == null ? "" : fhirVersion.trim();
    }

    public boolean isFhirR4() {
        return majorVersion().equals("4.0.1") || majorVersion().equals("4.0.0");
    }

    /** 可读的服务端身份，写进错误消息让人知道该找谁改。 */
    public String serverName() {
        String n = softwareName == null ? "" : softwareName.trim();
        String v = softwareVersion == null ? "" : softwareVersion.trim();
        if (n.isEmpty() && v.isEmpty()) {
            return "<服务器未声明 software>";
        }
        return n + (v.isEmpty() ? "" : " " + v);
    }

    /**
     * 能力声明的内容指纹（版本 + 操作清单）。
     *
     * <p>用于闸门缓存失效：指纹变了就说明服务端能力声明动过，
     * 缓存里的旧「支持」结论不再作数，必须重新读 {@code {base}/metadata}。
     */
    public String fingerprint() {
        String material = majorVersion() + "|" + String.join(",", declaredOperations);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(material.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new DictionaryException(DictionaryErrorCode.TERMS_RESPONSE_MALFORMED,
                    "计算能力声明指纹失败：%s", e.getMessage(), e);
        }
    }

    /** 服务端实际声明的操作清单（用于缺口消息）。空则显式说明「一条都没声明」。 */
    public String declaredOperationText() {
        if (declaredOperations.isEmpty()) {
            return "<该服务器在 CapabilityStatement 中一条操作都没有声明>";
        }
        return String.join("、", Collections.unmodifiableList(declaredOperations));
    }
}