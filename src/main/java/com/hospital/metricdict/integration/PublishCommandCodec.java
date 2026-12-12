package com.hospital.metricdict.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link PublishCommand} 的持久化编解码。
 *
 * <p><b>为什么发布命令要存成字符串</b>：重放队列要在服务重启后仍能重放，而重放必须
 * 「原封不动」地把当初那次写回再发一遍——原确认人、原确认时间、原幂等键、原字段语义。
 * 任何一样对不上，对端就可能把这次重放当成一次新的确认，于是同一条口径出现两条口径定义。
 * 所以这里存全量命令，而不是从界面表单重新拼一个「差不多的」命令。
 *
 * <p><b>刻意不碰 Jackson 的数据绑定</b>（{@code convertValue} / {@code JavaTimeModule}）：
 * 一是 record 与 {@code Instant} 的往返绑定要额外注册模块，少一处依赖少一处换库/换版本时的
 * 行为漂移；二是绑定失败时 Jackson 的报错对统计员毫无信息量。这里逐字段读，
 * 读不到就报「登记时的请求体已不可还原」，而不是悄悄塞一个默认值发出去。
 *
 * <p>字段名沿用写回客户端的请求体词汇（{@code confirmedBy} / {@code confirmedAt} …），
 * 这样肉眼看队列里的 JSON 就知道它对应哪一个端点的哪几个字段，不必来回翻代码。
 */
public final class PublishCommandCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PublishCommandCodec() {
    }

    // ---------------------------------------------------------------- 编码

    /** 发布命令 → 队列里那一行 {@code command_json}。 */
    public static String encode(PublishCommand command) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("caliberCode", command.caliberCode());
        n.put("version", command.version());
        n.put("confirmedBy", command.confirmer());
        n.put("confirmedAt", command.confirmedAt().toString());
        n.put("idempotencyKey", command.idempotencyKeyOrEmpty());

        ArrayNode mappings = n.putArray("mappings");
        for (PublishCommand.MappingElement m : command.mappings()) {
            ObjectNode e = mappings.addObject();
            e.put("viewName", m.viewName());
            e.put("columnOrdinal", m.columnOrdinal());
            e.put("columnName", m.columnName());
            e.put("sourceSystem", m.sourceSystem());
            e.put("sampleFingerprint", m.sampleFingerprint());
        }

        ArrayNode semantics = n.putArray("fieldSemantics");
        for (PublishCommand.FieldSemantics f : command.fieldSemantics()) {
            ObjectNode e = semantics.addObject();
            e.put("fieldName", f.fieldName());
            e.put("semanticType", f.semanticType());
            e.put("description", f.description());
        }
        return n.toString();
    }

    // ---------------------------------------------------------------- 解码

    /**
     * 队列里那一行 → 发布命令。<b>解码失败一律抛错，不返回半截命令</b>：
     * 半截命令发出去的后果比不重放严重得多——对端会收到一份字段缺一半的请求体并当成有效写回。
     */
    public static PublishCommand decode(String json) {
        if (json == null || json.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.DICT_REPLAY_PAYLOAD_LOST,
                    "待重放条目登记时的请求体为空，无法还原写回内容，请重新发起一次发布");
        }
        JsonNode n;
        try {
            n = MAPPER.readTree(json);
        } catch (Exception e) {
            throw new DictionaryException(DictionaryErrorCode.DICT_REPLAY_PAYLOAD_LOST,
                    "待重放条目登记时的请求体已不可解析，无法还原写回内容，请重新发起一次发布：%s",
                    e.getMessage());
        }
        if (n == null || !n.isObject()) {
            throw new DictionaryException(DictionaryErrorCode.DICT_REPLAY_PAYLOAD_LOST,
                    "待重放条目登记时的请求体不是 JSON 对象，无法还原写回内容，请重新发起一次发布");
        }

        List<PublishCommand.MappingElement> mappings = new ArrayList<>();
        for (JsonNode e : n.path("mappings")) {
            mappings.add(new PublishCommand.MappingElement(
                    text(e, "viewName", "映射元素"),
                    e.path("columnOrdinal").asInt(-1),
                    text(e, "columnName", "映射元素"),
                    text(e, "sourceSystem", "映射元素"),
                    text(e, "sampleFingerprint", "映射元素")));
        }
        List<PublishCommand.FieldSemantics> semantics = new ArrayList<>();
        for (JsonNode e : n.path("fieldSemantics")) {
            semantics.add(new PublishCommand.FieldSemantics(
                    text(e, "fieldName", "字段语义"),
                    text(e, "semanticType", "字段语义"),
                    text(e, "description", "字段语义")));
        }

        PublishCommand restored = new PublishCommand(
                text(n, "caliberCode", "发布命令"),
                n.path("version").asInt(-1),
                mappings,
                semantics,
                text(n, "confirmedBy", "发布命令"),
                instant(text(n, "confirmedAt", "发布命令")),
                text(n, "idempotencyKey", "发布命令"));
        // 字段规范在这一刻再兜一次：还原出来的命令若缺件，说明这一行本身就不该被重放。
        restored.requireComplete();
        return restored;
    }

    private static String text(JsonNode parent, String field, String what) {
        JsonNode v = parent.path(field);
        if (!v.isTextual() || v.asText().isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.DICT_REPLAY_PAYLOAD_LOST,
                    "待重放条目登记时的请求体缺少「%s」的「%s」，无法还原写回内容，请重新发起一次发布",
                    what, field);
        }
        return v.asText();
    }

    private static Instant instant(String raw) {
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException e) {
            throw new DictionaryException(DictionaryErrorCode.DICT_REPLAY_PAYLOAD_LOST,
                    "待重放条目登记时的确认时间「%s」无法解析为时间点，拒绝猜测，请重新发起一次发布", raw);
        }
    }

    // ---------------------------------------------------------------- 摘要

    /**
     * 响应摘要：对端可能回一大段 HTML 错误页，整段塞进队列表格会把界面撑爆。
     * 只留前 {@code max} 个字符并记下原长度，够回答「它到底说了什么」。
     */
    public static String digest(String raw, int max) {
        String s = raw == null ? "" : raw.strip();
        if (s.isEmpty()) {
            return "（对端无响应体）";
        }
        String flat = s.replaceAll("\\s+", " ");
        if (flat.length() <= max) {
            return flat;
        }
        return flat.substring(0, max) + "…（原长 %d 字符）".formatted(flat.length());
    }
}
