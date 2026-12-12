package com.hospital.metricdict.web;

import com.hospital.metricdict.metrics.RuntimeMetricKey;
import com.hospital.metricdict.metrics.RuntimeSummary;
import com.hospital.metricdict.metrics.RuntimeSummaryService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.Clock;
import java.util.List;

/**
 * 运行摘要页与摘要端点。
 *
 * <p>这个控制器对外只承诺一件事：<b>无论指标采没开、数据源通不通，页面和端点都返回 200</b>。
 * 取不到的行由 {@link RuntimeSummaryService} 落成「暂不可用」并写明原因，
 * 这里再用一层兜底把服务本身抛出的意外也接住——信息科开科务会时页面不能崩，
 * 「五行里有几行没取到」是能当场讲清楚的，「打开就报 500」不是。
 *
 * <p>摘要<b>只读不写</b>：点开这个页面不会确认任何一条映射，不会触发写回，
 * 也不会把重放队列清空。指标行与业务状态之间没有推力关系。
 */
@Controller
@RequestMapping("/runtime")
public class RuntimeSummaryController {

    private final RuntimeSummaryService summaries;
    private final Clock clock;

    public RuntimeSummaryController(RuntimeSummaryService summaries) {
        this(summaries, Clock.systemDefaultZone());
    }

    /**
     * 容器用的注入口。
     *
     * <p>本类有两个构造器，Spring 的「只有一个构造器就自动注入」隐式规则因此不生效，
     * 它会回头去找无参构造器——而这里没有，容器启动就会报
     * {@code No default constructor found}。所以必须点名标一下。
     */
    @Autowired
    public RuntimeSummaryController(RuntimeSummaryService summaries, Clock clock) {
        this.summaries = summaries == null ? new RuntimeSummaryService(null, java.util.Map.of()) : summaries;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    /** 运行摘要页。指标缺失时按行显示占位，不报错、不留空。 */
    @GetMapping
    public String page(@RequestParam(value = "view", required = false) String view, Model model) {
        RuntimeSummary summary = safeSummary(view);
        model.addAttribute("summary", summary);
        model.addAttribute("rows", summary.rows());
        model.addAttribute("view", view == null ? "" : view);
        return "runtime";
    }

    /** 摘要 JSON。同一份取数逻辑，供巡检脚本抓；不可用时仍是 200，行内 {@code available=false}。 */
    @GetMapping(value = "/summary", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RuntimeSummary> summary(@RequestParam(value = "view", required = false) String view) {
        return ResponseEntity.ok(safeSummary(view));
    }

    private RuntimeSummary safeSummary(String view) {
        try {
            return summaries.summary(view);
        } catch (RuntimeException | LinkageError ex) {
            String reason = ex.getMessage() == null || ex.getMessage().isBlank()
                    ? ex.getClass().getSimpleName()
                    : ex.getMessage();
            List<RuntimeSummary.Row> rows = RuntimeMetricKey.SUMMARY_ROWS.stream()
                    .map(key -> new RuntimeSummary.Row(key, key.label(), key.unit(), key.origin(),
                            false, key.placeholder(), "摘要取数异常：" + reason))
                    .toList();
            return new RuntimeSummary(clock.instant(), rows, true,
                    "运行摘要本次取数异常，五项指标全部显示「暂不可用」。请看服务日志，不要据此判断系统已停摆。");
        }
    }
}