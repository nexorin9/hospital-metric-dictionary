package com.hospital.metricdict.web;

import com.hospital.metricdict.caliber.BasisDigest;
import com.hospital.metricdict.caliber.Caliber;
import com.hospital.metricdict.caliber.CaliberRepository;
import com.hospital.metricdict.caliber.CaliberWorkflowService;
import com.hospital.metricdict.caliber.TransitionInitiator;
import com.hospital.metricdict.error.DictionaryException;
import com.hospital.metricdict.graph.CycleExemption;
import com.hospital.metricdict.graph.CycleExemptionRepository;
import com.hospital.metricdict.graph.DependencyCycleGuard;
import com.hospital.metricdict.impact.ChangeImpactService;
import com.hospital.metricdict.impact.ImpactEntry;
import com.hospital.metricdict.impact.ImpactList;
import com.hospital.metricdict.integration.MasterDataPublishService;
import com.hospital.metricdict.integration.PublishCommand;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * 「变更影响清单 + 依赖环告警 + 回滚入口」页。
 *
 * <p><b>这页是改口径前的最后一道人工关口</b>。改一条现行口径之前，信息科得先看清
 * 哪些下游会跟着变：哪些是登记时写明的（declared），哪些是规则跑出来的（derived），
 * 哪些查不到来源（unknown）。三类依据必须分开摆，因为「谁登记的」和「哪条规则推出来的」
 * 是两种不同的责任，追责和复核的路子不一样。
 *
 * <p><b>环告警为什么把发布按钮整个禁掉</b>：口径依赖成环意味着重算顺序不存在，
 * A 依赖 B、B 又依赖 A，此时点发布等于让下游按一个算不出来的顺序重算。
 * 系统不替人判断「这个环没关系」，只给两条路：人去消解环，或者人显式豁免并写下理由。
 * 豁免落 {@code caliber_cycle_exemption} 与审计，人签字承担，事后查得到是谁放的。
 *
 * <p><b>业务异常在本层接住并摊回本页</b>：{@code @ControllerAdvice} 会把异常换成一张通用错误页，
 * 那样整条影响清单、环告警和重试入口都会被抹掉，操作人得从头再来一次。
 */
@Controller
public class ImpactPageController {

    private final ChangeImpactService impactService;
    private final DependencyCycleGuard cycleGuard;
    private final CycleExemptionRepository exemptions;
    private final CaliberWorkflowService workflow;
    private final CaliberRepository calibers;
    private final MasterDataPublishService publishService;
    private final Clock clock;

    public ImpactPageController(ChangeImpactService impactService,
                                DependencyCycleGuard cycleGuard,
                                CycleExemptionRepository exemptions,
                                CaliberWorkflowService workflow,
                                CaliberRepository calibers,
                                MasterDataPublishService publishService,
                                Clock clock) {
        this.impactService = impactService;
        this.cycleGuard = cycleGuard;
        this.exemptions = exemptions;
        this.workflow = workflow;
        this.calibers = calibers;
        this.publishService = publishService;
        this.clock = clock;
    }

    /** 页面上的动作结果：成功、放行被拒、回滚结果都留在同一屏，不跳走。 */
    public record PageAction(boolean ok, String title, String errorCode, String message) {
    }

    /** 影响清单页。未指定口径时给出可选口径列表，不空转。 */
    @GetMapping("/impact")
    public String page(@RequestParam(value = "caliber", required = false) String caliber, Model model) {
        return render(caliber, model, null);
    }

    /**
     * 显式豁免依赖环：操作人与理由都必填，缺一即拒。
     *
     * <p>豁免不是「关掉告警」，它是一次有签字的放行：先写审计再落豁免记录，
     * 顺序反过来会出现「已放行但查不到是谁放的」。
     */
    @PostMapping("/impact/exempt")
    public String exempt(@RequestParam("caliber") String caliber,
                         @RequestParam("version") int version,
                         @RequestParam(value = "operator", required = false) String operator,
                         @RequestParam(value = "reason", required = false) String reason,
                         Model model) {
        try {
            CycleExemption granted = cycleGuard.grantExemption(caliber, version, operator, reason);
            return render(caliber, model, new PageAction(true, "已记显式豁免", "",
                    "已放行口径 '%s' 第 %d 版：环 %s；操作人 %s，理由与审计同在豁免记录里。"
                            .formatted(caliber, version,
                                    String.join(" → ", granted.cycleCodes()), granted.operator())));
        } catch (DictionaryException e) {
            return render(caliber, model, new PageAction(false, "未放行", e.code(), e.getMessage()));
        }
    }

    /**
     * 回滚：归档旧版并生成新版本，<b>不改写历史</b>。
     *
     * <p>回滚不是把版本号拨回去，而是拿归档版本的内容开一个新版本（状态回到 待确认），
     * 并把 prevVersion 指回被回滚的那一版。这样版本链上一眼能看出「这是回滚来的」，
     * 而被回滚的旧版记录仍然原样躺在链里，评审时能对照当时登的是什么。
     */
    @PostMapping("/impact/rollback")
    public String rollback(@RequestParam("caliber") String caliber,
                           @RequestParam("archivedVersion") int archivedVersion,
                           @RequestParam(value = "operator", required = false) String operator,
                           @RequestParam(value = "reason", required = false) String reason,
                           Model model) {
        try {
            Caliber created = workflow.rollback(caliber, archivedVersion, operator,
                    BasisDigest.KIND_MANUAL_NOTE, reason);
            return render(caliber, model, new PageAction(true, "已生成回滚版本", "",
                    "已按第 %d 版内容生成第 %d 版（待确认），被回滚的第 %d 版原文未改，仍在版本链上。"
                            .formatted(archivedVersion, created.version(), archivedVersion)));
        } catch (DictionaryException e) {
            return render(caliber, model, new PageAction(false, "未回滚", e.code(), e.getMessage()));
        }
    }

    /**
     * 发布：先把环闸口问一遍，再走主数据三段写回。
     *
     * <p>闸口这一句是刻意的重复校验：按钮虽然已经在页面上禁掉了，但提交地址是公开的，
     * 有人绕过页面直接 POST 也必须被同一条规则挡住——禁用按钮只是界面提示，不是权限。
     */
    @PostMapping("/impact/publish")
    public String publish(@RequestParam("caliber") String caliber,
                          @RequestParam("version") int version,
                          @RequestParam(value = "operator", required = false) String operator,
                          @RequestParam(value = "viewName", required = false) String viewName,
                          @RequestParam(value = "columnName", required = false) String columnName,
                          @RequestParam(value = "columnOrdinal", required = false) Integer columnOrdinal,
                          @RequestParam(value = "sourceSystem", required = false) String sourceSystem,
                          @RequestParam(value = "sampleFingerprint", required = false) String fingerprint,
                          @RequestParam(value = "fieldName", required = false) String fieldName,
                          @RequestParam(value = "semanticType", required = false) String semanticType,
                          @RequestParam(value = "fieldNote", required = false) String fieldNote,
                          Model model) {
        try {
            cycleGuard.assertPublishable(caliber, version);
            PublishCommand command = new PublishCommand(caliber, version,
                    List.of(new PublishCommand.MappingElement(viewName,
                            columnOrdinal == null ? 0 : columnOrdinal,
                            columnName, sourceSystem, fingerprint)),
                    List.of(new PublishCommand.FieldSemantics(fieldName, semanticType, fieldNote)),
                    operator, Instant.now(clock),
                    caliber + "-v" + version);
            MasterDataPublishService.PublishOutcome outcome =
                    publishService.publish(command, TransitionInitiator.HUMAN_CONFIRM,
                            operator, BasisDigest.KIND_MANUAL_NOTE, "变更影响清单页人工发布");
            String message = outcome.published()
                    ? "三段写回全成，口径 '%s' 第 %d 版已置已发布。".formatted(caliber, version)
                    : "写回未全成，口径状态未推进；首个失败环节：" + outcome.errorCode();
            return render(caliber, model,
                    new PageAction(outcome.published(), outcome.published() ? "已发布" : "发布未完成",
                            outcome.errorCode(), message));
        } catch (DictionaryException e) {
            return render(caliber, model, new PageAction(false, "未发布", e.code(), e.getMessage()));
        }
    }

    /**
     * 画页面。环是否阻断发布这一件事只在这里算一次，模板与提交入口读同一个结论，
     * 免得按钮显示能点、提交却被拒（或者反过来），页面自己打自己的脸。
     */
    private String render(String caliberCode, Model model, PageAction action) {
        if (caliberCode == null || caliberCode.isBlank()) {
            model.addAttribute("candidates", calibers.expansionCandidates());
            if (action != null) {
                model.addAttribute("action", action);
            }
            return "impact";
        }
        Caliber caliber = calibers.latestOf(caliberCode).orElse(null);
        if (caliber == null) {
            throw new DictionaryException(com.hospital.metricdict.error.DictionaryErrorCode.CALIBER_NOT_FOUND,
                    "口径 '%s' 不在院内字典里，先在口径登记页建档后再看影响清单".formatted(caliberCode));
        }
        ImpactList impact = impactService.impactOf(caliberCode);
        boolean exempt = exemptions.isExempt(caliberCode);
        model.addAttribute("caliber", caliber);
        model.addAttribute("impact", impact);
        model.addAttribute("inCycleEntries", impact.inCycleEntries());
        model.addAttribute("cycleBlocked", impact.originInCycle() && !exempt);
        model.addAttribute("cycleCodes", cycleCodesOf(impact));
        model.addAttribute("downstreamInCycle", impact.hasInCycleDownstream());
        model.addAttribute("exempt", exempt);
        model.addAttribute("exemptions", exemptions.replay(caliberCode));
        model.addAttribute("chain", calibers.versionChain(caliberCode, caliber.version()));
        model.addAttribute("archived", calibers.archivedVersions(caliberCode));
        if (action != null) {
            model.addAttribute("action", action);
        }
        return "impact";
    }

    /** 供模板取环告警要列的编码：被改动口径所在环；不在环里则取环内下游口径。 */
    static List<String> cycleCodesOf(ImpactList impact) {
        if (impact.originInCycle() && !impact.originCycleCodes().isEmpty()) {
            return impact.originCycleCodes();
        }
        return impact.inCycleEntries().stream().map(ImpactEntry::caliberCode).distinct().toList();
    }
}