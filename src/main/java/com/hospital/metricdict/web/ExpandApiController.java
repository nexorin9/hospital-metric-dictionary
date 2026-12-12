package com.hospital.metricdict.web;

import com.hospital.metricdict.expand.ExpandService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 口径展开的 JSON 端点。页面形态与接口形态共用同一个 {@link ExpandService}，保证两条路给出的
 * 候选集完全一致——信息科在浏览器上看一遍，转手就能用同一句诉求调接口拿结构化结果。
 *
 * <p>端点都不推进口径状态、不写库；口径原文点开走 {@code /api/caliber/{code}/versions/{version}}，
 * 定位到具体某一版而不是「最新一版」，避免两版并存时看错。
 */
@RestController
@RequestMapping("/api")
public class ExpandApiController {

    private final ExpandService expandService;

    public ExpandApiController(ExpandService expandService) {
        this.expandService = expandService;
    }

    /** POST /api/expand —— body: {"request": "上个月住院次均费用统方"} */
    @PostMapping("/expand")
    public ExpandService.ExpandResult expand(@RequestBody Map<String, String> body) {
        String request = body == null ? null : body.get("request");
        return expandService.expandRequest(request);
    }

    /** POST /api/expand/expression —— body: {"expression": "level: LV-INPATIENT, window: 2026-09-01/2026-09-30"} */
    @PostMapping("/expand/expression")
    public ExpandService.ExpandResult expandExpression(@RequestBody Map<String, String> body) {
        String expression = body == null ? null : body.get("expression");
        return expandService.expandExpression(expression);
    }

    /** GET /api/caliber/{code}/versions/{version} —— 口径原文与生效期间 */
    @GetMapping("/caliber/{code}/versions/{version}")
    public ExpandService.CaliberView caliber(@PathVariable("code") String code,
                                             @PathVariable("version") int version) {
        return expandService.caliberOf(code, version);
    }

    /** GET /api/health —— 依赖就绪状态：存储是否配置、术语服务对接端点是否配置。 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("service", "hospital-metric-dictionary");
        m.put("evaluated_on", expandService.today().toString());
        m.put("terminology", expandService.terminologyCheck());
        return m;
    }
}