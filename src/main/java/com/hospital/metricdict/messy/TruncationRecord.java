package com.hospital.metricdict.messy;

/**
 * 截断留痕。
 *
 * <p>截断在字典台账里是不可见的——台账里那列名就是 64 个码点，看不出它原来是 180 个。
 * 所以每一次截断都必须在这里留下一条<b>可查询</b>的记录，含截断后长度与原长度，
 * 否则科室拿着「这个列名跟字典里对不上」来问，没人能回答是哪一步截的、截了多少。
 *
 * @param viewName              报表视图名
 * @param colOrdinal            列序号（1 起）
 * @param field                 被截断的字段名（此处固定为列名）
 * @param truncatedLength       截断后码点数
 * @param originalLength        截断前码点数
 * @param limitCodePoints       本次使用的上限
 * @param reason                人可读原因
 */
public record TruncationRecord(
        String viewName,
        int colOrdinal,
        String field,
        int truncatedLength,
        int originalLength,
        int limitCodePoints,
        String reason) {

    public int truncatedCodePoints() {
        return truncatedLength;
    }

    /** 丢失的码点数，界面上直接显示「原长 180，截后 64，丢 116」。 */
    public int droppedCodePoints() {
        return originalLength - truncatedLength;
    }

    public String describe() {
        return "第 " + colOrdinal + " 列 '" + field + "' 原长 " + originalLength
                + " 个码点，按上限 " + limitCodePoints + " 截为 " + truncatedLength
                + " 个（丢 " + droppedCodePoints() + " 个）——" + reason;
    }
}