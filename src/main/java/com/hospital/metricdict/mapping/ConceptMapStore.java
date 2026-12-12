package com.hospital.metricdict.mapping;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 跨系统字段对照制品的只读仓储。
 *
 * <p><b>唯一硬规则：只有 {@link ConceptMapStatus#PUBLISHED} 的制品可被匹配查询读到。</b>
 * 草稿与待确认制品照样存着、照样能被界面列出来给人工复核，但它们不出现在
 * {@link #translate(List, List)} 的结果里。理由很直接：字段对照一旦进了口径展开，
 * 就会一路影响到统计口径数——一份没人确认过的对照关系混进去，后面每一版报表都带着它走，
 * 且没人查得出它是哪一步混进去的。
 *
 * <p>本轮是进程内只读视图（制品来自对接面 C 的写回与院内术语服务读入）；
 * 落地形态接的是院内主数据字典，接口与字段规范见 spec.md 的对接层说明。
 */
public class ConceptMapStore {

    private final Map<String, ConceptMap> byId = new LinkedHashMap<>();

    /** 登记或覆盖一份制品。同 id 覆盖，新状态立即生效（草稿→已发布的即时可见性）。 */
    public ConceptMapStore save(ConceptMap map) {
        if (map == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "ConceptMap 制品为空，拒绝入库");
        }
        byId.put(map.conceptMapId(), map);
        return this;
    }

    /** 取一份制品的<b>已发布</b>视图；草稿/待确认/不存在一律返回空。 */
    public Optional<ConceptMap> findPublished(String conceptMapId) {
        ConceptMap m = byId.get(conceptMapId);
        return m != null && m.visibleToMatch() ? Optional.of(m) : Optional.empty();
    }

    /** 不带可见性过滤的原始读取，仅供界面展示草稿用。 */
    public Optional<ConceptMap> findRaw(String conceptMapId) {
        return Optional.ofNullable(byId.get(conceptMapId));
    }

    public List<ConceptMap> listPublished() {
        List<ConceptMap> out = new ArrayList<>();
        for (ConceptMap m : byId.values()) {
            if (m.visibleToMatch()) {
                out.add(m);
            }
        }
        return out;
    }

    /** 对匹配查询可见的制品数——用来断言草稿确实没进视野。 */
    public int visibleCount() {
        return listPublished().size();
    }

    public int totalCount() {
        return byId.size();
    }

    /**
     * 跨系统匹配查询：拿已发布制品把报表列直译到院内口径。
     *
     * <p>两条过滤缺一不可：制品必须已发布；指向的口径不得处于已废止。
     * 返回的候选按制品来源系统 + 口径编码去重，同一口径只留一条。
     *
     * @param columns  待翻译的报表列
     * @param calibers 院内现行口径（用于剔除已废止口径；空表表示不做这道过滤）
     */
    public List<MatchCandidate> translate(List<ExportColumn> columns, List<Caliber> calibers) {
        java.util.Set<String> archived = new java.util.HashSet<>();
        if (calibers != null) {
            for (Caliber c : calibers) {
                if (c.status() != null && c.status().isArchived()) {
                    archived.add(c.caliberCode());
                }
            }
        }
        Map<String, MatchCandidate> dedup = new LinkedHashMap<>();
        for (ExportColumn col : columns) {
            for (ConceptMap map : listPublished()) {
                String code = map.lookup(col.colName());
                if (code.isEmpty() || archived.contains(code)) {
                    continue;
                }
                MatchCandidate cand = new MatchCandidate(code,
                        map.sourceSystem().isEmpty() ? map.conceptMapId() : map.sourceSystem(),
                        MatchPath.CONCEPT_MAP, MatchPath.CONCEPT_MAP.baseConfidence(),
                        "列 '" + col.colName() + "' 命中已发布对照制品 '" + map.conceptMapId() + "'");
                String key = map.conceptMapId() + "#" + code;
                dedup.merge(key, cand, MatchCandidate::betterThan);
            }
        }
        return new ArrayList<>(dedup.values());
    }

    /** 制品更新时间的便捷构造（测试与对接层读入共用）。 */
    public static ConceptMap of(String id, String sourceSystem, ConceptMapStatus status,
                                Map<String, String> elements) {
        return new ConceptMap(id, sourceSystem, status, elements, Instant.now());
    }
}
