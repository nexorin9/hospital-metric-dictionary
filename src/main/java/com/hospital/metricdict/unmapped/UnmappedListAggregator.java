package com.hospital.metricdict.unmapped;

import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;
import com.hospital.metricdict.mapping.MatchReport;
import com.hospital.metricdict.mapping.UnmappedColumn;
import com.hospital.metricdict.policy.PathThresholdPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把 {@link MatchReport} 里挂不上的列汇成一张可核对清单：列名、列序、样例形态摘要、
 * 已尝试的每条匹配路径与失败原因码。
 *
 * <p>本类只做归集，不做判定——判定早在 {@code DeterministicMatcher} 里做完了，
 * 这里不重排、不合并、不挑一条「最像的」出来当口径。
 *
 * <p>候选轨迹来源：匹配引擎的 {@code MatchReport} 只保留已挂载列的候选，
 * 未挂载列的候选就丢了，而清单恰恰最需要它们（「模式路径跑到多少分？」）。
 * 因此本类额外要求调用方传入 {@code candidateTrace}：列三元组 → 该列本轮产出的全部候选。
 * 缺这一段，清单只能写「未产出候选」，比不写还糟。
 */
public final class UnmappedListAggregator {

    /** 并列判定容差，与匹配引擎的判定口径一致。 */
    static final double EPS = 1e-9;

    private UnmappedListAggregator() {
    }

    /**
     * @param report        本轮匹配结果，取其中 {@code unmapped()} 部分
     * @param candidateTrace 列三元组 → 该列本轮产出的全部候选（跨路径，未过阈值也保留）
     * @param policy        逐路径阈值，用来说清「差多少」
     * @param extraCodes    列三元组 → 匹配之外附加的原因码（如依赖环阻断、多口径冲突）；
     *                      可为 {@code null}。这些原因优先于阈值原因——依赖环里的口径
     *                      不该靠调低阈值来「修好」
     */
    public static UnmappedList aggregate(MatchReport report,
                                         Map<String, List<MatchCandidate>> candidateTrace,
                                         PathThresholdPolicy policy,
                                         Map<String, Set<MatchFailureCode>> extraCodes) {
        if (report == null) {
            throw new IllegalArgumentException("匹配结果不得为空");
        }
        if (policy == null) {
            throw new IllegalArgumentException("置信度阈值策略不得为空");
        }
        Map<String, List<MatchCandidate>> trace = candidateTrace == null ? Map.of() : candidateTrace;
        Map<String, Set<MatchFailureCode>> extras = extraCodes == null ? Map.of() : extraCodes;

        List<UnmappedEntry> entries = new ArrayList<>();
        for (UnmappedColumn column : report.unmapped()) {
            String triple = column.triple();
            List<MatchCandidate> candidates = trace.getOrDefault(triple, List.of());
            List<AttemptedPath> paths = attemptedPaths(candidates, policy);
            Set<MatchFailureCode> extra = extras.getOrDefault(triple, Set.of());
            String detail = appendExtraReasons(column.detail(), extra);
            entries.add(new UnmappedEntry(
                    column.column().viewName(),
                    column.column().colOrdinal(),
                    column.column().colName(),
                    column.reason(),
                    primaryCode(column, extra),
                    paths,
                    column.nearestCaliberCode(),
                    column.nearestConfidence(),
                    UnmappedEntry.shapeOf(column.column()),
                    detail));
        }
        return new UnmappedList(report.viewName(), entries, report.totalColumns(), report.threshold());
    }

    /** 无附加原因码时的重载。 */
    public static UnmappedList aggregate(MatchReport report,
                                         Map<String, List<MatchCandidate>> candidateTrace,
                                         PathThresholdPolicy policy) {
        return aggregate(report, candidateTrace, policy, Map.of());
    }

    /** 逐路径还原尝试痕迹：跑了没有、最高多少分、卡没卡住。 */
    static List<AttemptedPath> attemptedPaths(List<MatchCandidate> candidates, PathThresholdPolicy policy) {
        List<AttemptedPath> out = new ArrayList<>(MatchPath.values().length);
        for (MatchPath path : MatchPath.values()) {
            double threshold = policy.thresholdFor(path);
            MatchCandidate best = bestOf(path, candidates);
            if (best == null) {
                // 本路径本轮没有产出任何候选 —— 不算失败，也不许被当成「试过了没过」
                out.add(AttemptedPath.notTried(path, threshold));
                continue;
            }
            if (hasTie(path, candidates, best)) {
                out.add(AttemptedPath.failed(path, threshold, best.confidence(), MatchFailureCode.TOP_TIE));
            } else if (best.confidence() + EPS < threshold) {
                out.add(AttemptedPath.failed(path, threshold, best.confidence(),
                        MatchFailureCode.BELOW_PATH_THRESHOLD));
            } else {
                out.add(AttemptedPath.passed(path, threshold, best.confidence()));
            }
        }
        return out;
    }

    private static MatchCandidate bestOf(MatchPath path, List<MatchCandidate> candidates) {
        MatchCandidate best = null;
        for (MatchCandidate c : candidates) {
            if (c.path() != path) {
                continue;
            }
            if (best == null || c.betterThan(best) == c) {
                best = c;
            }
        }
        return best;
    }

    private static boolean hasTie(MatchPath path, List<MatchCandidate> candidates, MatchCandidate best) {
        boolean tied = false;
        for (MatchCandidate c : candidates) {
            if (c.path() != path || c == best) {
                continue;
            }
            if (Math.abs(c.confidence() - best.confidence()) <= EPS
                    && !c.caliberCode().equals(best.caliberCode())) {
                tied = true;
                break;
            }
        }
        return tied;
    }

    /** 附加原因码（依赖环 / 多口径冲突）优先于阈值类原因。 */
    private static MatchFailureCode primaryCode(UnmappedColumn column, Set<MatchFailureCode> extra) {
        return firstBlocking(extra) != null ? firstBlocking(extra) : codeOf(column.reason());
    }

    /**
     * 把匹配之外的阻断原因并进说明文字。
     *
     * <p>只并入「硬阻断」两类：依赖环里挂不上的列，靠调低阈值是修不好的；
     * 多口径冲突同理。两类都写进说明，经办人才知道下一步该找谁，而不是只看到一个空泛的「未命中」。
     */
    private static String appendExtraReasons(String detail, Set<MatchFailureCode> extra) {
        StringBuilder sb = new StringBuilder(detail == null ? "" : detail);
        for (MatchFailureCode c : blockingOrder()) {
            if (extra != null && extra.contains(c)) {
                sb.append(sb.length() > 0 ? "；" : "").append(c.zh());
            }
        }
        return sb.toString();
    }

    private static MatchFailureCode firstBlocking(Set<MatchFailureCode> extra) {
        if (extra == null || extra.isEmpty()) {
            return null;
        }
        for (MatchFailureCode c : blockingOrder()) {
            if (extra.contains(c)) {
                return c;
            }
        }
        return null;
    }

    /** 硬阻断原因的固定顺序：环内否决先于多口径冲突（原因更根本）。 */
    private static List<MatchFailureCode> blockingOrder() {
        return List.of(MatchFailureCode.CYCLE_VETO, MatchFailureCode.MULTI_CALIBER_CONFLICT);
    }

    private static MatchFailureCode codeOf(com.hospital.metricdict.mapping.UnmappedReason reason) {
        return switch (reason) {
            case NO_HIT -> MatchFailureCode.NO_CANDIDATE;
            case BELOW_THRESHOLD -> MatchFailureCode.BELOW_PATH_THRESHOLD;
            case AMBIGUOUS -> MatchFailureCode.TOP_TIE;
            case UNDECIDED -> MatchFailureCode.UPSTREAM_UNDECIDED;
        };
    }
}