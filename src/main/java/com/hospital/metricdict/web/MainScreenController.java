package com.hospital.metricdict.web;

import com.hospital.metricdict.expand.ExpandService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Optional;

/**
 * 候选口径集主屏。
 *
 * <p>一屏之内摆齐三片，每片各占一块、互不混排：
 * <ol>
 *   <li>上方：本批批次信息（视图名、批次号、列数、阈值）；</li>
 *   <li>左侧：候选口径集，口径原文全文可点开，生效期间直接标出，
 *       已废止版本另起一片；</li>
 *   <li>右侧：本批列挂载结果（每列置信度与命中路径可见）；</li>
 *   <li>右侧下方：挂不上的列（独立成片，带失败原因码；
 *       术语服务不可达时该片显示显式错误码与未判定标记，不留空白）。</li>
 * </ol>
 *
 * <p>取数一律走 {@link MatchReportProvider} / {@link UnmappedListProvider} 两个接口，
 * 拿不到就是「未产出」而不是空结果；这样页面不会在没有数据时给出一个
 * 「全部挂上」的错误结论。
 */
@Controller
public class MainScreenController {

    /** 默认视图名：科务会上讲口径时对着报表视图问，视图名就是批次入口。 */
    public static final String DEFAULT_VIEW = "v_stat_outpatient";

    private final ExpandService expandService;
    private final MatchReportProvider reportProvider;
    private final UnmappedListProvider unmappedProvider;

    public MainScreenController(ExpandService expandService,
                                MatchReportProvider reportProvider,
                                UnmappedListProvider unmappedProvider) {
        this.expandService = expandService;
        // 构造注入容错：装配层已给出 EMPTY 默认实现，这里再兜一层，避免单元装配直接空指针。
        this.reportProvider = reportProvider == null ? MatchReportProvider.EMPTY : reportProvider;
        this.unmappedProvider = unmappedProvider == null ? UnmappedListProvider.EMPTY : unmappedProvider;
    }

    /** 首屏：未提交诉求句时给出引导态，仍带批次信息与术语服务状态。 */
    @GetMapping("/main")
    public String main(@RequestParam(value = "view", required = false) String view,
                       Model model) {
        String viewName = blankToDefault(view, DEFAULT_VIEW);
        model.addAttribute("viewName", viewName);
        model.addAttribute("today", expandService.today());
        model.addAttribute("screen", MainScreenView.of(null, viewName,
                Optional.empty(), Optional.empty(), expandService.terminologyCheck()));
        return "main";
    }

    /**
     * 主屏：把候选口径集与本批挂载结果一次摊开。
     *
     * @param request 诉求句；为空时退回首屏引导态，不报错
     */
    @GetMapping("/main/expand")
    public String expand(@RequestParam(value = "view", required = false) String view,
                         @RequestParam(value = "request", required = false) String request,
                         Model model) {
        String viewName = blankToDefault(view, DEFAULT_VIEW);
        model.addAttribute("viewName", viewName);
        model.addAttribute("today", expandService.today());
        model.addAttribute("request", request == null ? "" : request);

        if (request == null || request.isBlank()) {
            model.addAttribute("screen", MainScreenView.of(null, viewName,
                    Optional.empty(), Optional.empty(), expandService.terminologyCheck()));
            model.addAttribute("formError", "请先写一句口径诉求句，例如「门诊次均费用按年龄段拆」。");
            return "main";
        }

        ExpandService.ExpandResult result = expandService.expandRequest(request);
        model.addAttribute("screen", MainScreenView.of(result, viewName,
                safeFind(() -> reportProvider.findByView(viewName)),
                safeFind(() -> unmappedProvider.findByView(viewName)),
                result.terminology()));
        return "main";
    }

    /** 取数接口按约定只返回 {@link Optional}；运行时异常不吞，转成「未产出」由页面显式呈现。 */
    private <T> Optional<T> safeFind(java.util.function.Supplier<Optional<T>> finder) {
        try {
            return finder.get();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static String blankToDefault(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v.trim();
    }
}