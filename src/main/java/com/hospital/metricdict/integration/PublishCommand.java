package com.hospital.metricdict.integration;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

import java.time.Instant;
import java.util.List;

/**
 * 一次「写回院内主数据」的字段规范：口径编码、版本、映射元素、字段语义、确认人、确认时间，
 * <b>缺一不发请求</b>。
 *
 * <p>为什么这么严：口径一旦在院内主数据里置为已发布，下游报表、考核、报送都会按新口径取数。
 * 少一个确认人或一个确认时间就发出去，等于让一条没有责任人的口径生效——事后没人说得清
 * 是谁在哪天确认的。所以校验放在<b>发请求之前</b>，不靠对端来挡。
 *
 * @param caliberCode    口径编码（院内字典主键，必填）
 * @param version        口径版本号，从 1 起（必填）
 * @param mappings       映射元素：本次要挂到该口径上的报表列，至少一条（必填）
 * @param fieldSemantics 字段语义：该口径涉及的业务字段口径说明，至少一条（必填）
 * @param confirmer      确认人（必填；模型路径不得填写，走不到这里就被状态机拦住）
 * @param confirmedAt    确认时间（必填）
 * @param idempotencyKey 幂等键（可选，本轮仅原样透传；键的生成与并发冲突处理见 id 18）
 */
public record PublishCommand(String caliberCode,
                             int version,
                             List<MappingElement> mappings,
                             List<FieldSemantics> fieldSemantics,
                             String confirmer,
                             Instant confirmedAt,
                             String idempotencyKey) {

    public PublishCommand {
        mappings = mappings == null ? List.of() : List.copyOf(mappings);
        fieldSemantics = fieldSemantics == null ? List.of() : List.copyOf(fieldSemantics);
    }

    /**
     * 一条映射元素：把「某报表视图的某一列」挂到口径上。
     *
     * @param viewName          报表视图名
     * @param columnOrdinal     列序号（报表导出顺序内的稳定序号）
     * @param columnName        列名
     * @param sourceSystem      来源码表 system（厂商导出码表 / 院内码表）
     * @param sampleFingerprint 样例值指纹：样例形态变了就说明列口径被人动过，须重新确认
     */
    public record MappingElement(String viewName, int columnOrdinal, String columnName,
                                 String sourceSystem, String sampleFingerprint) {

        /** 映射 id：口径 + 版本 + 列序，全局唯一且可从这三个要素反查。 */
        public String mappingId(String caliberCode, int version) {
            return caliberCode + "-v" + version + "-c" + columnOrdinal;
        }

        public void requireComplete() {
            requireText(viewName, "映射元素缺少 viewName（报表视图名）：没有视图就无法定位列实体");
            if (columnOrdinal <= 0) {
                throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                        "映射元素 columnOrdinal=%d 非法：列序号从 1 起，同一视图内靠它保持列序稳定".formatted(columnOrdinal));
            }
            requireText(columnName, "映射元素缺少 columnName（列名）：列名是映射三元组之一");
            requireText(sourceSystem, "映射元素缺少 sourceSystem（来源码表 system）："
                    + "同一列名在不同码表下含义不同，没有来源码表就不敢宣称映射成立");
            requireText(sampleFingerprint, "映射元素缺少 sampleFingerprint（样例值指纹）："
                    + "没有指纹就无法在确认后判断样例形态是否已变");
        }
    }

    /**
     * 一条字段语义：对齐口径涉及的业务字段取值口径。
     *
     * @param fieldName    字段名
     * @param semanticType 语义类型（金额 / 人次 / 比率 / 标识 …）
     * @param description  口径说明，供信息科核对
     */
    public record FieldSemantics(String fieldName, String semanticType, String description) {

        public void requireComplete() {
            requireText(fieldName, "字段语义缺少 fieldName（字段名）");
            requireText(semanticType, "字段语义缺少 semanticType（语义类型）："
                    + "金额与人次口径不同，不分类的下游会按同一口径汇总");
            requireText(description, "字段语义缺少 description（口径说明）：没有说明的语义在评审时无法核对");
        }
    }

    /**
     * 发请求前的字段规范校验。任一项缺失即拒绝，
     * <b>不发出任何 HTTP 请求</b>，本地口径状态也保持不变（仍是 待确认）。
     */
    public void requireComplete() {
        requireText(caliberCode, "写回缺少 caliberCode（口径编码）：口径编码是院内字典主键，没有它对端无法定位记录");
        if (version < 1) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "写回 version=%d 非法：口径版本号从 1 起".formatted(version));
        }
        if (mappings.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "写回缺少映射元素：本次发布至少要挂一条报表列→口径映射，"
                            + "挂不上列的口径在下游报表里没人用得到");
        }
        for (MappingElement m : mappings) {
            m.requireComplete();
        }
        if (fieldSemantics.isEmpty()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "写回缺少字段语义：口径涉及哪些业务字段、按什么口径取数必须一并登记");
        }
        for (FieldSemantics f : fieldSemantics) {
            f.requireComplete();
        }
        requireText(confirmer, "写回缺少确认人：口径生效必须能追溯到具体的人，模型输出不得代填");
        if (confirmedAt == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "写回缺少确认时间：没有确认时间的口径无法判断它在哪一刻开始生效");
        }
    }

    /** 幂等键：给了就原样透传（本轮不生成，见 id 18）。 */
    public String idempotencyKeyOrEmpty() {
        return idempotencyKey == null ? "" : idempotencyKey.trim();
    }

    private static void requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD, message);
        }
    }
}