package com.hospital.metricdict.mapping;

import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;

/**
 * 一次「确认投递」的<b>幂等键</b>：{@code (view_name, col_name, sample_fingerprint, 口径编码, 口径版本)}。
 *
 * <p><b>为什么要有这把键</b>。确认这条动作的触发方不是一个人点一下完事，而是一堆会自己重试的入口：
 * 浏览器重复提交、跑批重投、网络抖动后界面重发、SSE 断线重连后补发。没有键的时候，
 * 这些重复投递会各自插一条确认记录，于是同一条报表列在库里有三条「已确认」结论，
 * 三个人各查各的，最后按谁的时间戳取数纯属运气。键的唯一性由数据库唯一索引兜底，
 * 不靠应用层的「先查后插」——先查后插在两个线程之间是有缝的。
 *
 * <p><b>四个分量各自钉死一件事</b>：
 * <ul>
 *   <li>{@code view_name + col_name}：哪一列。列序号刻意<b>不进</b>键：导出列登记表上
 *       {@code (view, ordinal)} 已唯一绑定一个列名，同序号换列名是
 *       {@code COLUMN_ORDINAL_CONFLICT} 的事，不该在这里再判一次。</li>
 *   <li>{@code sample_fingerprint}：这一列<b>当时长什么样</b>。同一个列名下个月口径值形态变了
 *       （金额列变成了比率列），那是另一次确认，必须算新投递，不能被旧键吞掉。</li>
 *   <li>{@code caliber_code + caliber_version}：确认到了哪一版的口径。口径改版要走评审重新确认，
 *       不能因为「列名没变」就沿用上一版的确认结论。</li>
 * </ul>
 *
 * <p>键用 {@link SampleNormalizer#sha1(String)} 取十六进制指纹，与 {@code sample_fingerprint}
 * 同一套算法，便于排障时肉眼比对；可读的四个分量另存库里，出事不用靠反解哈希。
 */
public record IdempotencyKey(String value) {

    /** 分量之间的分隔符：ASCII US，正常视图名 / 列名 / 编码里不会出现。 */
    public static final String FIELD_SEPARATOR = String.valueOf((char) 0x1f);

    public IdempotencyKey {
        if (value == null || value.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD, "幂等键不得为空串");
        }
    }

    /**
     * 按固定顺序拼四个分量后取指纹。<b>顺序是这份键的一部分</b>，改动会让历史幂等键全部失效、
     * 重放投递被当成新投递，因此这里没有把分量收进可变集合。
     */
    public static IdempotencyKey of(String viewName,
                                    String colName,
                                    String sampleFingerprint,
                                    String caliberCode,
                                    int caliberVersion) {
        require(viewName, "报表视图名");
        require(colName, "报表列名");
        require(sampleFingerprint, "样例值指纹");
        require(caliberCode, "口径编码");
        if (caliberVersion <= 0) {
            throw new DictionaryException(DictionaryErrorCode.INVALID_FIELD,
                    "口径版本号必须为正整数，实际为 %d", caliberVersion);
        }
        String raw = String.join(FIELD_SEPARATOR, viewName, colName, sampleFingerprint,
                caliberCode, Integer.toString(caliberVersion));
        return new IdempotencyKey(SampleNormalizer.sha1(raw));
    }

    private static void require(String field, String label) {
        if (field == null || field.isBlank()) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_FIELD,
                    "计算幂等键缺少「%s」，无法判定这次投递是不是上一次的重投", label);
        }
    }

    /** 只比值不比来源：同一把键即同一次投递，与谁算出来的无关。 */
    public boolean sameAs(IdempotencyKey other) {
        return other != null && value.equals(other.value());
    }
}