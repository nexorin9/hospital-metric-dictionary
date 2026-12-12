package com.hospital.metricdict.web;

import com.hospital.metricdict.error.DictionaryException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 「待确认映射列表 + 逐条确认 / 退回」页的入口。
 *
 * <p><b>为什么在这层自己兜住 {@link DictionaryException}</b>：全局 {@code @ControllerAdvice} 会把
 * 异常换成一张通用错误页，那样会把这一行从页面上整个抹掉——复核的人看到的只剩一句
 * 「操作失败」，既看不到这条列还挂在待确认，也看不到重试入口，得回头重跑一遍。
 * 所以本控制器把业务异常接住并原样摊回本页：状态不变、错误码在页面上、重试入口在页面上。
 *
 * <p><b>页面上没有任何「直接发布」入口</b>：确认与退回是两个分开的按钮，
 * 模板里除了 {@code /confirm/confirm} 与 {@code /confirm/reject} 之外不出现第三个提交地址，
 * 口径状态只能经这两条路被推进。
 */
@Controller
public class ConfirmPageController {

    private final PendingMappingService service;

    public ConfirmPageController(PendingMappingService service) {
        this.service = service;
    }

    /** 待确认映射列表。未指定视图时用主屏同一个默认视图，避免科务会对着两个入口报不同的视图名。 */
    @GetMapping("/confirm")
    public String list(@RequestParam(value = "view", required = false) String view, Model model) {
        return render(view, model, null);
    }

    /**
     * 确认一条映射：受理确认 → 触发三段写回 → 全成才显示已发布。
     *
     * <p>POST 之后直接重画本页而不重定向：确认结果、错误码、重试入口都要留在同一屏上，
     * 重定向会把这些上下文冲到下一页去，复核的人得再点回来才看得见。
     */
    @PostMapping("/confirm/confirm")
    public String confirm(@RequestParam(value = "view", required = false) String view,
                          @RequestParam("colOrdinal") int colOrdinal,
                          @RequestParam("colName") String colName,
                          @RequestParam(value = "sampleFingerprint", required = false) String fingerprint,
                          @RequestParam("caliberCode") String caliberCode,
                          @RequestParam("caliberVersion") int caliberVersion,
                          @RequestParam(value = "confirmedBy", required = false) String confirmedBy,
                          @RequestParam(value = "rowVersion", required = false) String rowVersion,
                          @RequestParam(value = "fieldName", required = false) String fieldName,
                          @RequestParam(value = "semanticType", required = false) String semanticType,
                          @RequestParam(value = "description", required = false) String description,
                          Model model) {
        PendingMappingService.ActionResult result;
        try {
            result = service.confirm(new PendingMappingService.ConfirmForm(
                    view, colOrdinal, colName, fingerprint, caliberCode, caliberVersion,
                    confirmedBy, rowVersion, fieldName, semanticType, description));
        } catch (DictionaryException e) {
            result = new PendingMappingService.ActionResult(false, false, false, false,
                    "未受理", e.code(), e.getMessage(), false, "", caliberCode, caliberVersion, null);
        }
        return render(view, model, result);
    }

    /** 退回一条映射。原因必填，原因入审计；退回不改口径状态。 */
    @PostMapping("/confirm/reject")
    public String reject(@RequestParam(value = "view", required = false) String view,
                         @RequestParam("colOrdinal") int colOrdinal,
                         @RequestParam("colName") String colName,
                         @RequestParam("caliberCode") String caliberCode,
                         @RequestParam("caliberVersion") int caliberVersion,
                         @RequestParam(value = "operator", required = false) String operator,
                         @RequestParam(value = "reason", required = false) String reason,
                         Model model) {
        PendingMappingService.ActionResult result;
        try {
            result = service.reject(new PendingMappingService.RejectForm(
                    view, colOrdinal, colName, caliberCode, caliberVersion, operator, reason));
        } catch (DictionaryException e) {
            result = new PendingMappingService.ActionResult(false, false, false, false,
                    "未受理", e.code(), e.getMessage(), false, "", caliberCode, caliberVersion, null);
        }
        return render(view, model, result);
    }

    private String render(String view, Model model, PendingMappingService.ActionResult result) {
        PendingMappingService.Page page = service.page(view);
        model.addAttribute("page", page);
        model.addAttribute("viewName", page.viewName());
        model.addAttribute("semanticTypes", PendingMappingService.SEMANTIC_TYPES);
        if (result != null) {
            model.addAttribute("result", result);
        }
        return "confirm";
    }
}