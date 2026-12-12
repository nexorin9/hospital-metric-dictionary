package com.hospital.metricdict.expand;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.isEmptyOrNullString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 主干端到端：一句中文取数诉求 → 候选口径集（≥2 条，每条带口径原文与生效期间）。
 *
 * <p>走真实的 Spring 装配（{@code DictionaryConfiguration} + Thymeleaf + Jackson），
 * 存储是 {@code DICT_SAMPLE_MODE=true} 的内存脱敏样例库——它是<b>测试替身</b>，不是院内对接方式。
 * 术语服务端点<b>故意不配</b>，用来守住「未配置就报 TERMS_NOT_CONFIGURED、不回落本地假接口」。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "dict.sample-mode=true",
        "fhir.terminology.base=",
        "fhir.terminology.token="
})
class ExpandServiceIT {

    /** 固定时钟：相对期间（「上个月」）折算必须可复算，不能跟着运行当天漂。 */
    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedTestClock() {
            return Clock.fixed(Instant.parse("2026-10-11T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
        }
    }

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ObjectMapper mapper;

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    @DisplayName("一句诉求 → 候选集 ≥2 条，每条带口径原文与生效期间")
    void requestYieldsAtLeastTwoCalibers() throws Exception {
        String body = """
                {"request": "上个月住院次均费用统方"}
                """;

        String json = mvc().perform(post("/api/expand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates", hasSize(greaterThanOrEqualTo(2))))
                .andExpect(jsonPath("$.candidateCount", greaterThanOrEqualTo(2)))
                // 候选必须带口径原文，科室统计员要能据此复核这条口径到底怎么算
                .andExpect(jsonPath("$.candidates[*].caliberText",
                        org.hamcrest.Matchers.everyItem(not(isEmptyOrNullString()))))
                // 生效期间：起日非空，止日允许为空（现行），可读期间两种都得有
                .andExpect(jsonPath("$.candidates[*].effectiveFrom",
                        org.hamcrest.Matchers.everyItem(not(isEmptyOrNullString()))))
                .andExpect(jsonPath("$.candidates[*].effectivePeriod",
                        org.hamcrest.Matchers.everyItem(containsString("~"))))
                // 映射层给出的时间窗：上个月 = 2026-09-01 ~ 2026-09-30
                .andExpect(jsonPath("$.mapping.windowFrom").value("2026-09-01"))
                .andExpect(jsonPath("$.mapping.windowTo").value("2026-09-30"))
                .andExpect(jsonPath("$.facets.level").value("LV-INPATIENT"))
                .andExpect(jsonPath("$.levelPath", containsString("住院口径层级")))
                .andExpect(jsonPath("$.expression", containsString("LV-INPATIENT")))
                .andExpect(jsonPath("$.blocked").value(false))
                .andReturn().getResponse().getContentAsString();

        Map<?, ?> result = mapper.readValue(json, Map.class);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) result.get("candidates");
        for (Map<String, Object> c : candidates) {
            // 候选要么是住院层级锚点自身，要么是挂在该锚点下的 MT-IN- 口径（层级锚点本身也是树上的一个节点）
            String code = (String) c.get("caliberCode");
            assertTrue("LV-INPATIENT".equals(code) || code.startsWith("MT-IN-"),
                    "候选必须落在住院层级内（锚点自身或 MT-IN- 前缀），实际 " + code);
            assertTrue(c.containsKey("effectiveTo"), "候选须带 effectiveTo 字段（无止日时为空串）");
            assertFalse(((String) c.get("caliberText")).isBlank(), "口径原文不得为空");
        }
        // 统计口径（MT-）才是科室统计员要看的那几条，层级锚点不算
        assertTrue(candidates.stream().filter(c -> ((String) c.get("caliberCode")).startsWith("MT-")).count() >= 2,
                "住院层级下至少要给出 2 条统计口径，实际 candidates=" + candidates);
        // 「住院出院人次」样例口径原文含「待定」，被发布前校验规则挡下 —— 挡下原因必须可核对
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rejected = (List<Map<String, Object>>) result.get("rejected");
        assertTrue(rejected.stream().anyMatch(r -> "MT-IN-DIS-002".equals(r.get("caliberCode"))),
                "含「待定」的口径应出现在被挡列表中，实际 rejected=" + rejected);
    }

    @Test
    @DisplayName("术语服务未配置 → 显式 TERMS_NOT_CONFIGURED，无本地兜底结果")
    void terminologyNotConfiguredIsExplicit() throws Exception {
        mvc().perform(post("/api/expand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\": \"上个月住院次均费用统方\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.terminology.online").value(false))
                .andExpect(jsonPath("$.terminology.configured").value(false))
                .andExpect(jsonPath("$.terminology.status").value("未配置对接端点"))
                .andExpect(jsonPath("$.terminology.errorCode").value("TERMS_NOT_CONFIGURED"))
                // 没有本地假接口顶上：声明资源列表为空
                .andExpect(jsonPath("$.terminology.resources", hasSize(0)));
    }

    @Test
    @DisplayName("抽不出任何口径判据 → 422 + REQUEST_UNMAPPED，错误码原样透出")
    void unmappableRequestIsRejected() throws Exception {
        mvc().perform(post("/api/expand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\": \"嗯\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error_code").value("REQUEST_UNMAPPED"))
                .andExpect(jsonPath("$.message", containsString("未抽取出")));
    }

    @Test
    @DisplayName("接口形态的诉求与表达式入口给出的候选集一致")
    void apiAndExpressionPathsAgree() throws Exception {
        String byRequest = mvc().perform(post("/api/expand")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"request\": \"上个月住院次均费用统方\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        String byExpression = mvc().perform(post("/api/expand/expression")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expression\": \"level: LV-INPATIENT, window: 2026-09-01/2026-09-30\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> a = (List<Map<String, Object>>) mapper.readValue(byRequest, Map.class).get("candidates");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> b = (List<Map<String, Object>>) mapper.readValue(byExpression, Map.class).get("candidates");

        assertEquals(a.size(), b.size(), "诉求映射出的表达式应与手工写出的等价表达式给出同一候选集");
        assertEquals(a.stream().map(x -> x.get("caliberCode") + "v" + x.get("version")).toList(),
                b.stream().map(x -> x.get("caliberCode") + "v" + x.get("version")).toList());
    }

    @Test
    @DisplayName("口径原文可点开：定位到具体某一版，不是最新一版")
    void caliberTextIsAddressableByVersion() throws Exception {
        // MT-OUT-DIAG-001 有 v1(已发布，止于 2025-06-30) 与 v2(待确认) 两版并存
        mvc().perform(get("/api/caliber/MT-OUT-DIAG-001/versions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.effectiveFrom").value("2024-01-01"))
                .andExpect(jsonPath("$.effectiveTo").value("2025-06-30"))
                .andExpect(jsonPath("$.caliberText", not(isEmptyOrNullString())));

        mvc().perform(get("/api/caliber/MT-OUT-DIAG-001/versions/2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.effectiveFrom").value("2025-07-01"))
                .andExpect(jsonPath("$.status").value("PENDING_CONFIRM"));

        // 不存在的版本要报明确错误码，不返回空对象
        mvc().perform(get("/api/caliber/MT-OUT-DIAG-001/versions/9"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("CALIBER_NOT_FOUND"));
    }

    @Test
    @DisplayName("页面形态：同一屏返回候选集与口径原文，术语未配置在界面上有标注")
    void pageShowsCandidatesOnOneScreen() throws Exception {
        mvc().perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("统计口径字典")))
                .andExpect(content().string(containsString("未配置对接端点")));

        mvc().perform(post("/expand").param("request", "上个月住院次均费用统方"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("LV-INPATIENT")))
                .andExpect(content().string(containsString("点开看口径原文")))
                .andExpect(content().string(containsString("2026-09-01")))
                // 候选集里至少有两条口径出现在页面上（同一屏，不翻页）
                .andExpect(content().string(containsString("MT-IN-BED-001")))
                .andExpect(content().string(containsString("MT-IN-COST-001")));
    }

    @Test
    @DisplayName("相对期间折算按固定时钟，可复算")
    void relativePeriodsFoldAgainstFixedClock() {
        assertEquals(LocalDate.of(2026, 9, 1), RequestExpressionMapper.resolve("上个月",
                LocalDate.of(2026, 10, 11))[0]);
        assertEquals(LocalDate.of(2026, 9, 30), RequestExpressionMapper.resolve("上个月",
                LocalDate.of(2026, 10, 11))[1]);
        assertEquals(LocalDate.of(2025, 10, 1), RequestExpressionMapper.resolve("去年同期",
                LocalDate.of(2026, 10, 11))[0]);
        assertEquals(LocalDate.of(2026, 7, 1), RequestExpressionMapper.resolve("上季",
                LocalDate.of(2026, 10, 11))[0]);
        assertEquals(LocalDate.of(2026, 9, 30), RequestExpressionMapper.resolve("上季",
                LocalDate.of(2026, 10, 11))[1]);
    }
}