package com.hospital.metricdict.messy;

/**
 * 脏数据解析层的硬上限。放在一个类里，是因为这些数字要能被审计、被用例复算，
 * 不能散落在各处的字面量里。
 *
 * <p>为什么有上限：厂商导出表头里出现过一句 400 字的口径全称说明，
 * 原样入库会让列名匹配在归一化之后仍然等值比较失败，而且把字典台账撑成大文本列。
 * 所以列名入库前截断，但**截断这件事必须留得住**（见 {@link TruncationRecord}）——
 * 截完不能装作没截，否则科室拿着一张列名对不上的对照表来问，谁也查不出是哪一步截的。
 */
public final class CsvLimits {

    /** 列名入库上限（按 Unicode 码点计，不用 char 数：生僻字是代理对，按 char 截会切出半个字）。 */
    public static final int MAX_COLUMN_NAME_CODE_POINTS = 64;

    /** 单条记录字段数上限。超过即报可读错误，不做静默截断——超了说明这不是本产品要吃的表。 */
    public static final int MAX_FIELDS_PER_ROW = 512;

    private CsvLimits() {
    }
}
