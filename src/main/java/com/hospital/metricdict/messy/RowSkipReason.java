package com.hospital.metricdict.messy;

/** 跳过一条记录的原因。 */
public enum RowSkipReason {

    /** 整条只有空白（导出程序留下的分隔行、或文件末尾多出来的换行）。 */
    BLANK_ROW("空行"),

    /** 字段数与表头不一致（列被截断、拼接错位、或这根本不是同一张表的行）。 */
    FIELD_COUNT_MISMATCH("字段数与表头不一致"),

    /**
     * 引号未闭合。字段边界根本判定不出来，整条记录无法切分，
     * 只能整条跳过——按最后一列猜着补齐的话，这条记录会被拆错位置并混进台账。
     */
    UNCLOSED_QUOTE("引号未闭合，字段边界判定不出"),

    /**
     * 字段数超出单行上限。多半是分隔符被当成了普通字符（导出程序没加引号），
     * 判定为非本产品可处理的导出表，整行跳过而不是截断入库。
     */
    TOO_MANY_FIELDS("字段数超出单行上限");

    private final String label;

    RowSkipReason(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}