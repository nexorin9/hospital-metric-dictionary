package com.hospital.metricdict.mapping;

import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.model.CaliberBrief;
import com.hospital.metricdict.model.ModelCallAudit;
import com.hospital.metricdict.model.ModelCallAuditRepository;
import com.hospital.metricdict.model.ModelCallException;
import com.hospital.metricdict.model.ModelCallMeta;
import com.hospital.metricdict.model.ModelFailureKind;
import com.hospital.metricdict.model.ModelGateway;
import com.hospital.metricdict.model.ModelRanking;
import com.hospital.metricdict.model.ModelCallTrace;
import com.hospital.metricdict.model.ModelRankingRequest;
import com.hospital.metricdict.ops.Metrics;
import com.hospital.metricdict.prompt.PromptIdentity;
import com.hospital.metricdict.prompt.PromptTemplateRef;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 列映射的降级编排器：确定性路径先行，模型只做候选集内的重排，
 * 模型缺席或不可达时<b>退回确定性结果并标 needs-review</b>。
 *
 * <p>三处刻意的设计：
 *
 * <p><b>其一，先跑确定性再考虑模型。</b>模型拿到的永远是确定性路径已经筛过的候选集，
 * 所以模型不可达时我们并不是「什么都没算出来」，而是有确定性的答案在手。
 * 这也是为什么降级不是报错：降级丢的是<b>排序精度</b>，不是<b>可用性</b>。
 *
 * <p><b>其二，非模型异常一律上抛，不吞。</b>只有 {@link ModelCallException}
 * 会被转成降级草稿。像 {@code SAMPLE_NOT_DEIDENTIFIED} 这种
 * {@link DictionaryException} 会原样抛出——样例里混进了患者可识别明细，
 * 那是必须让人看见的拒收，不是可以用「降级」两个字盖过去的噪声。
 * 把安全拒收也包装成「降级继续」，等于给了一条绕过守卫的路。
 *
 * <p><b>其三，降级必留痕。</b>每一次外发尝试都写一行审计，包括没发出去的那次
 * （{@code NOT_CONFIGURED}）。信息科判断「要不要去查网络 / 查凭据」就靠这张表。
 */
public final class ModelFallbackMapper {

    private final DeterministicMatcher deterministic;
    private final ModelGateway gateway;               // 可为 null：未接入模型时的常态
    private final ModelCallAuditRepository auditRepo;  // 可为 null：未接存储时不留痕
    private final Metrics metrics;                    // 可为 Metrics.NOOP

    /** 完整装配：确定性匹配 + 模型网关 + 审计仓储 + 指标。 */
    public ModelFallbackMapper(DeterministicMatcher deterministic,
                               ModelGateway gateway,
                               ModelCallAuditRepository auditRepo,
                               Metrics metrics) {
        if (deterministic == null) {
            throw new DictionaryException(DictionaryErrorCode.MISSING_ENGINE,
                    "降级编排器缺少确定性匹配器：模型只做重排，没有它就没有可退回的底座");
        }
        this.deterministic = deterministic;
        this.gateway = gateway;
        this.auditRepo = auditRepo;
        this.metrics = metrics == null ? Metrics.NOOP : metrics;
    }

    /** 未接入模型时的装配：退化成一个纯确定性编排器。 */
    public ModelFallbackMapper(DeterministicMatcher deterministic) {
        this(deterministic, null, null, Metrics.NOOP);
    }

    public DeterministicMatcher deterministic() {
        return deterministic;
    }

    public Metrics metrics() {
        return metrics;
    }

    /** 单列映射。产出草稿，永不自动推进任何状态。 */
    public MappingDraft map(ExportColumn column, List<Caliber> calibers) {
        List<MatchCandidate> candidates = deterministic.candidatesFor(column, calibers);
        MatchCandidate best = pickBest(candidates);

        if (gateway == null || !gateway.configured()) {
            return unconfigured(column, candidates, best);
        }

        // 候选集为空时连请求都不发：模型对空集排序没有意义，白白耗一次外发。
        if (candidates.isEmpty()) {
            return new MappingDraft(column, candidates, null, null, false, null,
                    "确定性路径未命中任何口径候选，模型路径无从排序");
        }

        ModelRankingRequest request = buildRequest(column, candidates);
        String inputDigest = ModelCallAudit.digestOf(request.triple()
                + "|样例形态条数=" + request.sampleSummary().size()
                + "|候选=" + String.join(",", request.candidateCodes()));

        Instant requestedAt = Instant.now();
        long t0 = System.nanoTime();
        ModelRanking ranking;
        try {
            ranking = gateway.rank(request);
        } catch (ModelCallException e) {
            long elapsed = elapsedMs(t0);
            metrics.recordModelCall(column.viewName(), true);
            // 审计行只写摘要：失败信息里同样不能带凭据或样例明文。
            ModelCallAudit audit = new ModelCallAudit(0L, gateway.describe(), gateway.modelName(),
                    column.viewName(), column.colOrdinal(), column.colName(),
                    requestedAt, elapsed, candidates.size(), 0,
                    inputDigest, ModelCallAudit.EMPTY_DIGEST, true, e.failure(),
                    e.failure().zh() + "：已退回确定性路径，草稿标 needs-review",
                    new ModelCallTrace(column.triple(),
                            best == null ? "" : best.caliberCode(),
                            // 降级行照样带模板指针：出参是空，但「本来打算用哪一版提示」
                            // 是排障时判断「改版能不能解释这次异常」的关键信息，不能一并丢掉。
                            new PromptIdentity(gateway.promptTemplateRef(), ModelCallAudit.EMPTY_DIGEST)));
            persist(audit, column);
            return new MappingDraft(column, candidates, best,
                    best == null ? null : best.path(), true, e.failure(),
                    "模型" + e.failure().zh() + "，本列退回确定性路径并需人工复核");
        }

        long elapsed = elapsedMs(t0);
        ModelCallMeta meta = ranking.meta();
        ModelCallAudit audit = new ModelCallAudit(0L, gateway.describe(),
                meta == null ? "" : meta.model(),
                column.viewName(), column.colOrdinal(), column.colName(),
                requestedAt, elapsed, candidates.size(),
                meta == null ? 0 : meta.promptChars(),
                inputDigest,
                ModelCallAudit.digestOf(ranking.explanation()),
                false, null, "",
                new ModelCallTrace(column.triple(),
                        ranking.best() == null ? "" : ranking.best().caliberCode(),
                        meta == null ? gateway.promptIdentity(request) : meta.prompt()));
        persist(audit, column);
        metrics.recordModelCall(column.viewName(), false);

        MatchCandidate modelBest = ranking.best();
        if (modelBest == null) {
            // 模型给了合法响应但排序为空：不硬凑，按确定性结果走并留痕说明。
            return new MappingDraft(column, candidates, best,
                    best == null ? null : best.path(), false, null,
                    "模型返回空排序，采用确定性路径建议");
        }
        MatchCandidate capped = withConfidence(modelBest, ranking.cappedConfidence());
        return new MappingDraft(column, candidates, capped, MatchPath.MODEL, false, null,
                ranking.explanation());
    }

    /**
     * 把模型给的候选换成压过置信度上限的版本。
     * 模型排序可能整体重排，所以这里保模型的先后，但逐条压置信度——
     * 顺序是语义判断，可以听模型的；置信度是数量判断，让它自己报就是让它自己打分。
     */
    private static MatchCandidate withConfidence(MatchCandidate c, double confidence) {
        return new MatchCandidate(c.caliberCode(), c.caliberName(), c.path(), confidence, c.reason());
    }

    private ModelRankingRequest buildRequest(ExportColumn column, List<MatchCandidate> candidates) {
        List<CaliberBrief> briefs = new ArrayList<>(candidates.size());
        for (MatchCandidate c : candidates) {
            briefs.add(new CaliberBrief(c.caliberCode(), c.caliberName()));
        }
        return new ModelRankingRequest(column.viewName(), column.colOrdinal(), column.colName(),
                column.sampleValues(), briefs);
    }

    /**
     * 未配置模型对接端点时的降级。请求根本没发出去，所以没有耗时可言（记 0），
     * 出参指纹留 {@link ModelCallAudit#EMPTY_DIGEST} 占位——两列恒非空，
     * 排障时一眼能看出「这行压根没有出参」。
     */
    private MappingDraft unconfigured(ExportColumn column,
                                      List<MatchCandidate> candidates,
                                      MatchCandidate best) {
        String gatewayDesc = gateway == null ? "未接入模型网关" : gateway.describe();
        metrics.recordModelCall(column.viewName(), true);
        persist(new ModelCallAudit(0L, gatewayDesc, gateway == null ? "" : gateway.modelName(),
                column.viewName(), column.colOrdinal(), column.colName(),
                Instant.now(), 0L, candidates.size(), 0,
                ModelCallAudit.digestOf(column.triple() + "|未外发"),
                ModelCallAudit.EMPTY_DIGEST, true, ModelFailureKind.NOT_CONFIGURED,
                "未配置模型对接端点，未发出任何请求，采用确定性路径",
                // 请求没发出去，因此没有拼装指纹；模板指针仍记下来：
                // 这行说的是「那段时间未配置模型」，换个说法是「别去查提示改版，查配置」。
                new ModelCallTrace(column.triple(), best == null ? "" : best.caliberCode(),
                        new PromptIdentity(
                                gateway == null ? PromptTemplateRef.none() : gateway.promptTemplateRef(),
                                ModelCallAudit.EMPTY_DIGEST))), column);
        return new MappingDraft(column, candidates, best,
                best == null ? null : best.path(), true, ModelFailureKind.NOT_CONFIGURED,
                "本轮未配置模型对接端点，模型路径不产出候选，直接采用确定性路径");
    }

    private void persist(ModelCallAudit audit, ExportColumn column) {
        if (auditRepo == null) {
            return;
        }
        List<String> secrets = new ArrayList<>(column.sampleValues());
        auditRepo.append(audit, secrets);
    }

    /** 候选集已按置信度降序，这里直接取头一个。 */
    private static MatchCandidate pickBest(List<MatchCandidate> candidates) {
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    private static long elapsedMs(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }
}