package com.hospital.metricdict.web;

import com.hospital.metricdict.metrics.Metrics;
import com.hospital.metricdict.metrics.RuntimeMetricKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 运行摘要页的<b>真实渲染</b>验收（Task 30 · 步骤 3）。
 *
 * <p>与 {@code RuntimeMetricsTest} 分工：那边用直接构造的服务类断言取数与合并语义，
 * 那边用 standaloneSetup 时没有 ViewResolver，渲染不出 HTML。这一组走真实 Spring 上下文 +
 * 真实 Thymeleaf，断言的是<b>信息科屏幕上真正能看到的东西</b>——五行都在、取不到的落占位、
 * 降级条挂出来、视图名回填。
 *
 * <p><b>替身边界</b>：本轮未实连任何院内生产服务。{@code dict.sample-mode=true} 用的是内存库 +
 * 脱敏样例口径，{@code fhir.terminology.base=} 为空即代表「没配术语端点」，
 * 两者都是本机替身，<b>不得</b>被当作最终集成面。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "dict.sample-mode=true",
        "fhir.terminology.base=",
        "fhir.terminology.token="
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
@DisplayName("运行摘要页渲染")
class RuntimeSummaryPageIT {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private Metrics metrics;

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    @DisplayName("未产生任何运行数据时：五行都在、取不到的是占位、降级条挂出来")
    void rendersFivePlaceholderRowsWithDegradedNotice() throws Exception {
        String html = mvc().perform(get("/runtime"))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("id=\"summary-table\""), "缺运行摘要表");
        for (RuntimeMetricKey key : RuntimeMetricKey.SUMMARY_ROWS) {
            assertTrue(html.contains(key.label()),
                    "缺「" + key.label() + "」这一行；摘要固定五行，少一行界面上就少一条");
            assertTrue(html.contains("id=\"metric-" + key.key() + "\""),
                    "缺「" + key.label() + "」的行标识，前端定位与用例断言都靠它");
        }
        assertEquals(RuntimeMetricKey.SUMMARY_ROWS.size(), countOf(html, "id=\"metric-"),
                "页面上渲染出的指标行数应为 5");
        assertTrue(html.contains("id=\"degraded-notice\""),
                "一项都没跑过时必须挂降级条，否则占位会被读成 0");
        assertTrue(html.contains("暂不可用"), "取不到的行应显示占位文案");
        assertFalse(html.contains("id=\"healthy-notice\""), "有行取不到就不该同时显示「全部取到」");
    }

    @Test
    @DisplayName("记录型指标跑过之后：有值的行渲染数字并去掉占位样式")
    void rendersRecordedValuesOnceTheyExist() throws Exception {
        metrics.withLongMetric(RuntimeMetricKey.EXPAND_DURATION_MS.key(), 31L);
        metrics.withIntegerMetric(RuntimeMetricKey.EXPAND_COUNT.key(), 1);
        metrics.withMetric(RuntimeMetricKey.MAPPING_HIT_RATE.key(), 0.75d, (old, incoming) -> incoming);

        String html = mvc().perform(get("/runtime"))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("31 毫秒"), "记录型指标应把值渲染上屏");
        assertTrue(html.contains("75%"), "命中率应按百分号渲染");
        assertTrue(html.contains("记录型"), "取数方式要标出来：记录型与采样型不能混着看");
        assertTrue(html.contains("采样型"), "采样型标签也要渲染");
        assertTrue(html.contains("id=\"degraded-notice\""),
                "只跑了记录型，采样型仍有取不到的行（没配术语端点），降级条应继续挂着");
    }

    @Test
    @DisplayName("带上报表视图名：视图名回填，待确认条数按这一批取")
    void echoesViewNameBackToTheForm() throws Exception {
        String html = mvc().perform(get("/runtime").param("view", "门诊收入月报"))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("门诊收入月报"), "视图名应回填，供统计员看清这一批是哪一批");
        assertTrue(html.contains("本批未产出挂载结果"),
                "样例模式下没有真实挂载结果，待确认条数应说明原因而不是显示 0 条");
    }

    @Test
    @DisplayName("摘要端点：回 200，五行齐全，取不到的行 available=false")
    void jsonEndpointReturnsFiveRowsWithoutServerError() throws Exception {
        MockHttpServletResponse response = mvc().perform(get("/runtime/summary").param("view", "门诊收入月报"))
                .andReturn().getResponse();

        // 必须按 UTF-8 解码：getContentAsString() 在响应没带 charset 时会退回 ISO-8859-1，
        // 指标显示名全是中文，一按默认编码解就成乱码——那是解码口的问题，不是端点没回中文。
        String body = response.getContentAsString(StandardCharsets.UTF_8);

        assertTrue(String.valueOf(response.getContentType()).contains(MediaType.APPLICATION_JSON_VALUE),
                "摘要端点应声明 JSON，实际：" + response.getContentType());
        assertTrue(body.startsWith("{"), "应回 JSON，实际拿到：" + body);
        for (RuntimeMetricKey key : RuntimeMetricKey.SUMMARY_ROWS) {
            assertTrue(body.contains("\"" + key.name() + "\""), "摘要 JSON 缺指标位 " + key.name());
            assertTrue(body.contains("\"" + key.label() + "\""), "摘要 JSON 缺显示名 " + key.label());
        }
        assertTrue(body.contains("\"degraded\":true"), "样例环境下有行取不到，应标明这是降级读数");
        assertTrue(body.contains("\"available\":false"), "取不到的行不得报成有值");
        assertTrue(body.contains("暂不可用"), "取不到的行要带占位文案与原因");
        assertTrue(body.contains("\"placeholder\":true"), "占位样式标志要随行返回，界面据此灰字渲染");
    }

    /** 数一遍某个片段在 HTML 里出现了几次；用来断言「不多不少五行」。 */
    private static int countOf(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }
}
