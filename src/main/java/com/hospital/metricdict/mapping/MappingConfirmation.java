package com.hospital.metricdict.mapping;

import java.time.Instant;

/**
 * 一条<b>在册的映射确认</b>：某个报表列的三元组，此刻绑定到哪一版口径、是谁在什么时候确认的。
 *
 * <p><b>为什么单独建一张确认表，而不直接在列绑定表上记一笔</b>。列绑定表
 * （{@code export_column_binding}）记的是「这列当前指向谁」，它是为了<b>取数</b>服务的，
 * 里面只有最新结论，没有过程。而确认这件事在院内是要<b>留痕</b>的：谁点了确认、确认到哪一版、
 * 当时这列的样例长什么样，事后要能倒查——尤其是两个人抢同一条映射时，
 * 必须能指出「先到的是谁」。
 *
 * <p><b>状态只有一种取值 {@code CONFIRMED}，这不是省事而是刻意的</b>。确认记录一经落库就代表
 * 「统计口径管理员已在界面上点过确认」，是<b>人工确认事实</b>的存证；它不是口径的业务状态。
 * 口径的「待确认 → 已发布」要走集成面 C 写回成功才推进（见
 * {@code MasterDataPublishService}），若确认记录自称「已发布」，就会出现
 * 「映射说已发布、口径说待确认」两处口径打架，取数的人不知道该信哪个。
 *
 * @param idempotencyKey    这次确认投递的幂等键，库上有唯一索引
 * @param viewName          报表视图名
 * @param colOrdinal        该视图内的列序号
 * @param colName           列名
 * @param sampleFingerprint 确认时这列的样例值指纹
 * @param caliberCode       确认到的口径编码
 * @param caliberVersion    确认到的口径版本
 * @param confirmedBy       确认人（院内账号标识）
 * @param confirmedAt       确认时刻
 * @param rowVersion        行版本号，乐观锁 CAS 用；每被顶替一次 +1
 */
public record MappingConfirmation(IdempotencyKey idempotencyKey,
                                  String viewName,
                                  int colOrdinal,
                                  String colName,
                                  String sampleFingerprint,
                                  String caliberCode,
                                  int caliberVersion,
                                  String confirmedBy,
                                  Instant confirmedAt,
                                  long rowVersion) {

    /** 确认记录的库内状态取值。见类型注释：只有「已确认」一种，刻意不叫「已发布」。 */
    public static final String STATUS = "CONFIRMED";

    /**
     * 新确认行的初始行版本号。库里约定 {@code row_version} 从 1 起步，
     * 0 留作「不存在」，调用方拿 0 当 {@code expectedRowVersion} 时必然 CAS 失败。
     */
    public static final long INITIAL_ROW_VERSION = 1L;
}