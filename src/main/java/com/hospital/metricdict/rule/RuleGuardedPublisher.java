package com.hospital.metricdict.rule;

import com.hospital.metricdict.caliber.TransitionInitiator;
import com.hospital.metricdict.error.DictionaryErrorCode;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.integration.MasterDataPublishService;
import com.hospital.metricdict.integration.PublishCommand;

import java.util.List;
import java.util.Map;

/**
 * 带规则闸门的发布入口：<b>规则闸门在前，写回编排在后</b>。
 *
 * <p>存在的理由只有一条：规则跑不起来时，<b>一个写回请求都不许发出去</b>。
 * 闸门拦下时本类直接抛错并原样返回，压根不碰
 * {@link MasterDataPublishService}——所以调用方能拿到两个硬保证：
 * <ul>
 *   <li>本地口径仍停在「待确认」，没有发布审计行；</li>
 *   <li>院内主数据端点一次都没被调用。</li>
 * </ul>
 *
 * <p>这里不做「失败也算发布成功」的兜底，也不做「跳过这条规则继续发」。
 * 一条规则没跑起来，口径就不能生效——技术上的「跑不起来」和业务上的
 * 「校验不通过」在这里被刻意分成两种可见的结果，便于现场分头去处理。
 *
 * <p>闸门结论可在不发布的情况下单独预查（{@link #preCheck}），
 * 供界面上「发布前先看看会卡在哪」用。预查同样会按当次执行留审计，
 * 重复预查会重复留痕——审计里每多一行就代表闸门真跑过一次，
 * 因此预查只在人工点开时调用，不要在页面渲染里无条件跑。
 */
public final class RuleGuardedPublisher {

    private final RulePublishGate gate;
    private final MasterDataPublishService publishService;

    public RuleGuardedPublisher(RulePublishGate gate, MasterDataPublishService publishService) {
        if (gate == null) {
            throw new IllegalArgumentException("带闸门的发布入口需要一个规则闸门");
        }
        if (publishService == null) {
            throw new DictionaryException(DictionaryErrorCode.DICT_NOT_CONFIGURED,
                    "发布入口未接入院内主数据写回服务，口径一律不得置已发布");
        }
        this.gate = gate;
        this.publishService = publishService;
    }

    public RulePublishGate gate() {
        return gate;
    }

    public MasterDataPublishService publishService() {
        return publishService;
    }

    /** 只跑规则闸门，不发起写回：发布前预演，返回是否会被拦下与拦下的原因。 */
    public RulePublishGate.Report preCheck(List<String> ruleFiles, Map<String, Object> facts, String operator) {
        return gate.check(ruleFiles, facts, operator);
    }

    /**
     * 过闸门再发布。
     *
     * <p>闸门不通过就抛错并<b>原样返回</b>——委托的发布服务一次都不会被调用，
     * 因此本地状态与院内主数据都不会因这次发布而改变。
     *
     * @param ruleFiles 发布前要跑的规则文件；不允许为空
     * @param facts     被校验的口径事实（含 {@code caliber_code} 等字段）
     * @throws DictionaryException 规则跑不起来（缺引擎 / 缺文件 / 语法错）或校验命中违规时
     */
    public MasterDataPublishService.PublishOutcome publish(PublishCommand command,
                                                           TransitionInitiator initiator,
                                                           String operator,
                                                           String basisKind,
                                                           String basisRaw,
                                                           List<String> ruleFiles,
                                                           Map<String, Object> facts) {
        RulePublishGate.Report report = gate.check(ruleFiles, facts, operator);
        if (report.blocksPublish()) {
            throw blocked(report);
        }
        // 只有闸门全过，才允许走到写回编排：写回全成功才会置「已发布」
        return publishService.publish(command, initiator, operator, basisKind, basisRaw);
    }

    /**
     * 阻断异常：错误码取<b>第一条</b>故障（顺序与规则声明顺序一致），
     * 消息里逐条列出全部故障与各自的恢复路径。
     */
    private static DictionaryException blocked(RulePublishGate.Report report) {
        RulePublishGate.Failure first = report.failures().isEmpty() ? null : report.failures().get(0);
        DictionaryErrorCode code = first == null ? DictionaryErrorCode.INVALID_FIELD : first.code();
        StringBuilder sb = new StringBuilder();
        sb.append("发布前规则校验未通过，已阻断本次发布，口径保持待确认，未发起任何写回请求。");
        if (first != null) {
            sb.append(' ').append(report.failures().size() == 1 ? "故障：" : "共 %d 条故障：".formatted(report.failures().size()));
            for (RulePublishGate.Failure f : report.failures()) {
                sb.append(' ').append(f.line());
            }
        }
        List<String> violations = report.violations();
        if (!violations.isEmpty()) {
            sb.append(" 校验违规：").append(String.join("；", violations));
        }
        if (!report.covered()) {
            // 走到这里说明有规则既没进 results 也没进 failures——属于闸门自身缺陷，宁可报错也不放行
            sb.append(" 另有 %d 条规则未产生任何执行结论，本次一律按未通过处理。"
                    .formatted(report.uncovered()));
        }
        return new DictionaryException(code, sb.toString());
    }
}