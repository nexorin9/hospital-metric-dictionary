package com.hospital.metricdict.model;

import com.hospital.metricdict.prompt.PromptTemplateRef;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一条<b>调用链回放</b>：按口径码或按映射 id 查出来的、这一列/这一口径的模型调用全过程。
 *
 * <p>复核人问的问题从来不是「模型调了吗」，而是<b>「当时是用哪一版提示、
 * 哪个模型、跑通还是降级」</b>。所以每一步刻意排成同一组列，横向一读就是一张时间线：
 * 版本号在变、模型在换、降级标志在跳——三样一起看，才能判断
 * 「这次差异是口径真的变了，还是只是提示词改了一版」。
 *
 * <p>只有 id 与指纹，<b>没有提示正文、没有样例值</b>。回放的用途是定位，
 * 而不是还原：定位到版本号之后，去模板版本表里调该版正文做 diff，走的是
 * 「模板库」这条路，不在审计表旁边另存一份明细样本。
 */
public record ModelCallReplay(QueryKind queryKind, String queryKey, List<Step> steps) {

    public enum QueryKind {
        BY_CALIBER_CODE("按口径编码"),
        BY_MAPPING_ID("按映射 id"),
        BY_TEMPLATE("按提示模板版本");

        private final String zh;

        QueryKind(String zh) {
            this.zh = zh;
        }

        public String zh() {
            return zh;
        }
    }

    /** 调用链上的一步。字段顺序即回放页的列顺序，别随意调换。 */
    public record Step(long auditId,
                       String mappingId,
                       String caliberCode,
                       String model,
                       PromptTemplateRef template,
                       String promptDigest,
                       long latencyMs,
                       boolean degraded,
                       ModelFailureKind failure,
                       Instant requestedAt) {

        public String summary() {
            return "#%d %s 模型=%s 提示=%s 耗时=%dms %s".formatted(
                    auditId,
                    requestedAt,
                    model.isEmpty() ? "-" : model,
                    template.summary(),
                    latencyMs,
                    degraded ? "降级(" + (failure == null ? "-" : failure.zh()) + ")" : "正常");
        }
    }

    public ModelCallReplay {
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    public int size() {
        return steps.size();
    }

    public long degradedCount() {
        return steps.stream().filter(Step::degraded).count();
    }

    /** 这条链上出现过几个不同的提示模板版本——大于 1 就说明中途改过版。 */
    public Set<String> templateVersions() {
        Set<String> out = new LinkedHashSet<>();
        for (Step s : steps) {
            out.add(s.template().present() ? s.template().summary() : "未挂模板");
        }
        return out;
    }

    public Set<String> models() {
        Set<String> out = new LinkedHashSet<>();
        for (Step s : steps) {
            out.add(s.model().isEmpty() ? "-" : s.model());
        }
        return out;
    }

    /** 最新一步的模板指针：排查时通常先看「最后那次跑的是哪一版」。 */
    public PromptTemplateRef latestTemplate() {
        PromptTemplateRef last = PromptTemplateRef.none();
        for (Step s : steps) {
            last = s.template();
        }
        return last;
    }

    /** 给界面/日志用的一行式回放视图。 */
    public String render() {
        StringBuilder sb = new StringBuilder();
        sb.append("%s %s：共 %d 次调用，降级 %d 次，提示版本 %s，模型 %s"
                .formatted(queryKind.zh(), queryKey, size(), degradedCount(),
                        String.join(" / ", templateVersions()), String.join(" / ", models())));
        for (Step s : steps) {
            sb.append("\n  ").append(s.summary());
        }
        return sb.toString();
    }

    /** 由审计行批量组装回放；审计仓储是唯一取数口径，回放层不再另写一条 SQL。 */
    public static ModelCallReplay of(QueryKind kind, String key, List<ModelCallAudit> audits) {
        List<Step> steps = new ArrayList<>(audits == null ? 0 : audits.size());
        if (audits != null) {
            for (ModelCallAudit a : audits) {
                steps.add(new Step(a.auditId(), a.mappingId(), a.caliberCode(), a.model(),
                        a.promptIdentity().template(), a.promptIdentity().promptDigest(),
                        a.latencyMs(), a.degraded(), a.failure(), a.requestedAt()));
            }
        }
        return new ModelCallReplay(kind, key, steps);
    }
}