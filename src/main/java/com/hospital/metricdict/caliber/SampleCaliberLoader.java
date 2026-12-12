package com.hospital.metricdict.caliber;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 脱敏样例口径制品加载器。
 *
 * <p>样例只含类别级口径定义（编码/名称/说明/生效期间），不含患者、结算实例等任何
 * 真实标识。它的作用是让主干在没有院内只读报表库时也能被可核对地跑通，
 * <b>不是</b>最终对接面：生产口径仍走 {@code DB_URL} 指向的院内字典存储。
 */
public final class SampleCaliberLoader {

    private SampleCaliberLoader() {
    }

    /** 从 classpath 上的样例文件加载（如 {@code sample-data/calibers.json}）。 */
    public static List<Caliber> loadFromClasspath(String resource) {
        ClassLoader cl = SampleCaliberLoader.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(resource)) {
            if (in == null) {
                throw new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                        "样例口径文件 '%s' 不在 classpath 上", resource);
            }
            return load(in);
        } catch (IOException e) {
            throw new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                    "读取样例口径文件 '%s' 失败：%s", resource, e.getMessage(), e);
        }
    }

    public static List<Caliber> load(InputStream in) {
        JsonNode root;
        try {
            root = new ObjectMapper().readTree(in);
        } catch (IOException e) {
            throw new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                    "样例口径文件不是合法 JSON：%s", e.getMessage(), e);
        }
        JsonNode arr = root.get("calibers");
        if (arr == null || !arr.isArray()) {
            throw new DictionaryException(DictionaryErrorCode.CALIBER_NOT_FOUND,
                    "样例口径文件缺少 calibers 数组，无法装载");
        }
        List<Caliber> out = new ArrayList<>(arr.size());
        for (JsonNode n : arr) {
            out.add(toCaliber(n));
        }
        return out;
    }

    private static Caliber toCaliber(JsonNode n) {
        Caliber.Builder b = Caliber.builder()
                .caliberCode(text(n, "caliber_code"))
                .version(n.path("version").asInt(1))
                .caliberName(text(n, "caliber_name"))
                .caliberText(text(n, "caliber_text"))
                .status(CaliberStatus.valueOf(text(n, "status")));
        if (n.hasNonNull("parent_code")) {
            b.parentCode(n.get("parent_code").asText());
        }
        if (n.hasNonNull("effective_from")) {
            b.effectiveFrom(LocalDate.parse(n.get("effective_from").asText()));
        }
        if (n.hasNonNull("effective_to")) {
            b.effectiveTo(LocalDate.parse(n.get("effective_to").asText()));
        }
        if (n.hasNonNull("prev_version")) {
            b.prevVersion(n.get("prev_version").asInt());
        }
        if (n.hasNonNull("declared_downstream")) {
            List<String> down = new ArrayList<>();
            n.get("declared_downstream").forEach(x -> down.add(x.asText()));
            b.declaredDownstream(down);
        }
        b.updatedAt(Instant.EPOCH);
        return b.build();
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    /** 供规则取事实用：把口径压成字段名 → 文本值的扁平视图。 */
    public static java.util.Map<String, Object> factsOf(Caliber c) {
        java.util.Map<String, Object> facts = new java.util.LinkedHashMap<>();
        facts.put("caliber_code", c.caliberCode());
        facts.put("caliber_name", c.caliberName());
        facts.put("caliber_text", c.caliberText());
        facts.put("status", c.status().name());
        facts.put("parent_code", c.parentCode());
        facts.put("version", c.version());
        facts.put("effective_from", c.effectiveFrom() == null ? "" : c.effectiveFrom().toString());
        facts.put("effective_to", c.effectiveTo() == null ? "" : c.effectiveTo().toString());
        facts.put("declared_downstream", c.declaredDownstream().isEmpty() ? "" : String.join(",", c.declaredDownstream()));
        return facts;
    }

    /** 规则文件里给出的算子若引用了未登记字段，运行前给出可读提示。 */
    public static List<String> knownFactFields() {
        return Arrays.asList("caliber_code", "caliber_name", "caliber_text", "status",
                "parent_code", "version", "effective_from", "effective_to", "declared_downstream");
    }
}
