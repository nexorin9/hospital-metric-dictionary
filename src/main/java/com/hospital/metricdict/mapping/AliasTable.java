package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 列名别名表：把院内各系统对同一字段的不同写法收到一条口径编码上。
 *
 * <p>为什么需要它：精确匹配只能覆盖「字典里怎么写、导出表里就怎么写」的系统，
 * 一旦某个系统把「西药费」叫成「西药费用」，精确路径立刻失效。别名表是这条缝的人工兜底，
 * 它的值必须来自院内确认过的对照关系，不是猜的——所以别名命中给 0.80 而不是更高，
 * 永远低于精确命中。
 *
 * <p>建表时键一律走 {@link ColumnNameNormalizer#key(String)} 归一化，
 * 别名表内部不保存任何未归一化的原始写法，避免两套写法并存时静默失效。
 */
public class AliasTable {

    private final Map<String, String> aliasToCaliberCode = new LinkedHashMap<>();

    /** 空表：所有列都只能走精确/模式路径，别名一律不命中。 */
    public AliasTable() {
    }

    public static AliasTable of(Map<String, String> raw) {
        AliasTable t = new AliasTable();
        raw.forEach(t::put);
        return t;
    }

    public AliasTable put(String alias, String caliberCode) {
        if (alias == null || alias.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "别名表存在空别名，拒绝入库");
        }
        if (caliberCode == null || caliberCode.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "别名 '%s' 未指向任何口径编码，别名必须挂在具体口径上", alias);
        }
        aliasToCaliberCode.put(ColumnNameNormalizer.key(alias), caliberCode);
        return this;
    }

    /** 按归一化后的键查口径编码；查不到返回空串（不返回 null）。 */
    public String lookup(String columnName) {
        if (columnName == null) {
            return "";
        }
        return aliasToCaliberCode.getOrDefault(ColumnNameNormalizer.key(columnName), "");
    }

    public int size() {
        return aliasToCaliberCode.size();
    }

    public boolean isEmpty() {
        return aliasToCaliberCode.isEmpty();
    }

    /** 只读视图，供界面展示别名覆盖情况。 */
    public Map<String, String> view() {
        return Map.copyOf(aliasToCaliberCode);
    }
}
