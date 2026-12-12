package com.hospital.metricdict.graph;

import java.time.Instant;

/**
 * 一条「依赖环放行」豁免记录。
 *
 * <p>环本身不是错误，是设计没写完：有的口径确实是历史遗留的双向引用，
 * 线上报表一直在用，只是当初没人敢删。这种情况不靠把环藏起来解决，
 * 而是留一条有主、有理由、可查的豁免——放行是人的决定，不是算法的结果。
 *
 * @param exemptionId 自增号
 * @param caliberCode 被豁免的口径编码
 * @param cycleCodes   豁免当时这条口径所处环的成员清单（快照）
 * @param operator     放行人
 * @param reason       放行理由原文（必须非空）
 * @param grantedAt    放行时间
 * @param revoked      是否已撤销
 */
public record CycleExemption(long exemptionId,
                             String caliberCode,
                             java.util.List<String> cycleCodes,
                             String operator,
                             String reason,
                             Instant grantedAt,
                             boolean revoked) {

    public CycleExemption {
        cycleCodes = cycleCodes == null ? java.util.List.of() : java.util.List.copyOf(cycleCodes);
    }
}