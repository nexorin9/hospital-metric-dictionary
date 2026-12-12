package com.hospital.metricdict.policy;

import com.hospital.metricdict.mapping.MatchCandidate;
import com.hospital.metricdict.mapping.MatchPath;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 置信度阈值分流服务（核心模块③的决策深度）。
 *
 * <p>把「挂上了 / 挂不上」升级成「挂上了但要不要人看一眼」：
 * <ol>
 *   <li>按 {@link PathThresholdPolicy} 取该候选所在路径的阈值档，低于即 needs-review；</li>
 *   <li>环内命中即 needs-review，<b>置信度再高也不例外</b>；</li>
 *   <li>同列命中多条已发布口径即 needs-review。</li>
 * </ol>
 *
 * <p><b>这三条都不是置信度问题</b>：环内命中意味着挂上去之后重算顺序排不出先后，
 * 多口径冲突意味着一次挂载会同时改动两条已发布口径的展开面。
 * 这两种情况下「字面上更像」并不能替人承担「改了以后数字算哪套口径」的责任，
 * 所以它们是<b>一票否决</b>，不走阈值、不参与加权。
 *
 * <p>本服务只产出判定，<b>不推进任何业务状态</b>：needs-review 与否只决定该列
 * 进人工确认队列还是进自动放行队列，两条路的终点都是 待确认，
 * 由人确认后才可能进入已发布。
 */
public class ConfidenceTriageService {

    private static final double EPS = 1e-9;

    private final PathThresholdPolicy policy;
    private final CycleMembershipProbe cycleProbe;
    private final Clock clock;

    public ConfidenceTriageService(PathThresholdPolicy policy) {
        this(policy, CycleMembershipProbe.none(), Clock.systemUTC());
    }

    public ConfidenceTriageService(PathThresholdPolicy policy,
                                   CycleMembershipProbe cycleProbe,
                                   Clock clock) {
        this.policy = policy == null ? PathThresholdPolicy.defaults() : policy;
        this.cycleProbe = cycleProbe == null ? CycleMembershipProbe.none() : cycleProbe;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public PathThresholdPolicy policy() {
        return policy;
    }

    /** 跑完一列的分流判定。候选为空（四条路径均无命中）时直接判 needs-review。 */
    public TriageDecision triage(TriageRequest req) {
        Instant at = Instant.now(clock);
        MatchCandidate top = req == null ? null : req.best();

        if (req == null) {
            return new TriageDecision("", null, null, 0.0, TriageReason.BELOW_PATH_THRESHOLD,
                    List.of(TriageReason.BELOW_PATH_THRESHOLD), Set.of(), true,
                    "分流请求为空，无候选可判，一律进 needs-review", at);
        }
        if (top == null) {
            return new TriageDecision(req.triple(), null, null, 0.0, TriageReason.BELOW_PATH_THRESHOLD,
                    List.of(TriageReason.BELOW_PATH_THRESHOLD), Set.of(), true,
                    "列 '" + req.triple() + "' 四条路径均无候选，无阈值可比，一律 needs-review", at);
        }

        MatchPath path = top.path() == null ? MatchPath.PATTERN : top.path();
        double threshold = policy.thresholdFor(path);

        Set<TriageReason> vetoes = new LinkedHashSet<>();
        StringBuilder detail = new StringBuilder();

        // ① 低于该路径的阈值档
        if (top.confidence() + EPS < threshold) {
            vetoes.add(TriageReason.BELOW_PATH_THRESHOLD);
            detail.append("路径").append(path.zh()).append("阈值 ")
                    .append(String.format("%.2f", threshold))
                    .append("，本候选 ").append(String.format("%.2f", top.confidence()))
                    .append(" 未达线；");
        }

        // ② 环内命中——一票否决，不看置信度
        boolean inCycle = cycleProbe.inCycle(top.caliberCode());
        if (inCycle) {
            vetoes.add(TriageReason.IN_DEPENDENCY_CYCLE);
            detail.append("口径 '").append(top.caliberCode())
                    .append("' 当前落在依赖环内，重算顺序排不出先后，即便置信度 ")
                    .append(String.format("%.2f", top.confidence()))
                    .append(" 也不自动放行；");
        }

        // ③ 同列命中多条已发布口径——一次挂载会同时改动多条已发布口径的展开面
        Set<String> published = req.hitPublishedCalibers();
        if (published.size() >= 2) {
            vetoes.add(TriageReason.MULTI_CALIBER_CONFLICT);
            detail.append("同列同时命中 ").append(published.size())
                    .append(" 条已发布口径 [").append(String.join(", ", published))
                    .append("]，挂载会同时改动它们的展开面；");
        }

        boolean needsReview = !vetoes.isEmpty();
        if (detail.length() == 0) {
            detail.append("路径").append(path.zh()).append("，置信度 ")
                    .append(String.format("%.2f", top.confidence()))
                    .append(" ≥ 阈值 ").append(String.format("%.2f", threshold))
                    .append("，不在环内，未命中其它已发布口径，可自动放行至 待确认");
        }

        List<TriageReason> vetoList = List.copyOf(vetoes);
        return new TriageDecision(req.triple(), top, top, threshold,
                vetoList.isEmpty() ? TriageReason.CLEAR : vetoList.get(0),
                vetoList, published, needsReview, detail.toString(), at);
    }

    /** 批量分流。列数与请求数一一对应，没有列被静默丢掉。 */
    public List<TriageDecision> triageAll(List<TriageRequest> requests) {
        List<TriageDecision> out = new ArrayList<>();
        if (requests != null) {
            for (TriageRequest r : requests) {
                out.add(triage(r));
            }
        }
        return out;
    }

    /** 分流汇总：needs-review 数与自动放行数，供运行摘要一行展示。 */
    public TriageSummary summarize(List<TriageDecision> decisions) {
        int needs = 0;
        Map<MatchPath, Integer> byPath = new EnumMap<>(MatchPath.class);
        if (decisions != null) {
            for (TriageDecision d : decisions) {
                if (d.requiresHumanConfirm()) {
                    needs++;
                }
                MatchPath p = d.bestByPath() == null ? null : d.bestByPath().path();
                if (p != null) {
                    byPath.merge(p, 1, Integer::sum);
                }
            }
        }
        int total = decisions == null ? 0 : decisions.size();
        return new TriageSummary(total, needs, total - needs, byPath);
    }
}