package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一份跨系统字段对照制品：源系统字段键 → 院内口径编码。
 *
 * <p>{@code elements} 的键是<b>归一化后</b>的源字段名（{@link ColumnNameNormalizer#key(String)}），
 * 存原始写法等于把「同一个字段两种写法」的问题又带回来一次。构造时统一归一化，
 * 所以无论写入方给的是 {@code 血红蛋白含量(HB)} 还是 {@code 血红蛋白含量_hb}，
 * 落到制品里都是同一个键。
 *
 * <p>状态决定可见性：只有 {@link ConceptMapStatus#PUBLISHED} 会被匹配查询读到，
 * 草稿与待确认一律不可见——未确认的猜测一旦参与匹配，后面每一版口径对照都会带着它走。
 */
public record ConceptMap(
        String conceptMapId,
        String sourceSystem,
        ConceptMapStatus status,
        Map<String, String> elements,
        Instant updatedAt) {

    public ConceptMap {
        if (conceptMapId == null || conceptMapId.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "ConceptMap 缺少 concept_map_id，无法定位制品");
        }
        if (status == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "ConceptMap '%s' 缺少状态，草稿/待确认/已发布必须显式声明", conceptMapId);
        }
        Map<String, String> norm = new LinkedHashMap<>();
        if (elements != null) {
            for (Map.Entry<String, String> e : elements.entrySet()) {
                String k = ColumnNameNormalizer.key(e.getKey());
                String v = e.getValue();
                if (k.isEmpty() || v == null || v.isBlank()) {
                    throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                            "ConceptMap '%s' 存在未归一化或无口径指向的对照项：'%s' -> '%s'",
                            conceptMapId, e.getKey(), v);
                }
                norm.put(k, v);
            }
        }
        elements = Map.copyOf(norm);
        sourceSystem = sourceSystem == null ? "" : sourceSystem;
    }

    /** 该制品在匹配查询中是否可见。 */
    public boolean visibleToMatch() {
        return status.readableByMatch();
    }

    /** 查一个归一化键对应的口径编码；不可见或查不到都返回空串。 */
    public String lookup(String columnName) {
        if (!visibleToMatch()) {
            return "";
        }
        return elements.getOrDefault(ColumnNameNormalizer.key(columnName), "");
    }
}
