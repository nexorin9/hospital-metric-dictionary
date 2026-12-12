package com.hospital.metricdict.web;

import com.hospital.metricdict.expand.ExpandService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 口径展开页：一屏之内把「机器怎么理解这句话」和「按哪几条口径算」摆在同一页。
 *
 * <p>面向的是信息科接口工程师与科室统计员——他们贴进来的是一句大白话
 * 「上个月住院次均费用统方」，要带走的是一份带口径原文与生效期间、可以逐条核对的候选清单。
 * 因此首屏必须同时给：映射出来的表达式与判据、候选口径、被挡下的口径及原因、术语服务对接状态。
 *
 * <p>页面只读。展开不推进口径状态，也不回写院内主数据。
 */
@Controller
public class ExpandController {

    private final ExpandService expandService;

    public ExpandController(ExpandService expandService) {
        this.expandService = expandService;
    }

    @GetMapping("/")
    public String home(Model model) {
        model.addAttribute("today", expandService.today());
        model.addAttribute("terminology", expandService.terminologyCheck());
        return "expand";
    }

    @PostMapping("/expand")
    public String expand(@RequestParam("request") String request, Model model) {
        model.addAttribute("today", expandService.today());
        model.addAttribute("terminology", expandService.terminologyCheck());
        if (request == null || request.isBlank()) {
            model.addAttribute("error", "请先写一句取数诉求，例如「上个月住院次均费用统方」");
            return "expand";
        }
        model.addAttribute("request", request);
        // 异常由 DictionaryExceptionAdvice 接管，页面形态下渲染错误页而非 JSON
        model.addAttribute("result", expandService.expandRequest(request));
        return "expand";
    }
}